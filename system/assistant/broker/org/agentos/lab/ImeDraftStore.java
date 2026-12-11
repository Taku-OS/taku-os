package org.agentos.lab;

import java.io.IOException;
import java.net.URI;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Bounded, package-scoped unsent draft staging for Taku's signed IME (InputConnection insertion).
 * Works across apps even when an editor window uses FLAG_SECURE; never auto-sends.
 */
final class ImeDraftStore {
    static final long DEFAULT_TTL_MS = 10 * 60_000L;
    static final int MAX_DRAFTS = 16;
    static final int MAX_TEXT_LENGTH = 4000;
    static final int MAX_LABEL_LENGTH = 120;
    static final int MAX_URL_LENGTH = 2048;
    private static final Set<String> TIKTOK_PACKAGES = Set.of("com.zhiliaoapp.musically", "com.ss.android.ugc.trill");

    interface Presence {
        void update(long untilMs) throws Exception;
    }

    record Draft(String owner, String id, String packageName, String text, String targetUrl, String label, long expiresAtMs) {}

    private final Map<String, Draft> byPackage = new LinkedHashMap<>();
    private final Presence presence;

    ImeDraftStore(Presence presence) {
        this.presence = presence;
    }

    synchronized JSONObject stage(String owner, String packageName, String text, String targetUrl, String label, long nowMs)
            throws Exception {
        prune(nowMs);
        String pkg = validPackage(packageName);
        String body = validText(text);
        String url = validTargetUrl(targetUrl);
        if (url.isEmpty() && TIKTOK_PACKAGES.contains(pkg)) throw new IOException("DRAFT_TARGET_URL_REQUIRED");
        String title = validLabel(label);
        Draft previous = byPackage.get(pkg);
        if (previous != null && !previous.owner().equals(owner)) throw new IOException("DRAFT_PACKAGE_BUSY");
        if (previous == null && byPackage.size() >= MAX_DRAFTS) throw new IOException("DRAFT_STORE_FULL");

        long expiresAt = nowMs + DEFAULT_TTL_MS;
        String id = UUID.randomUUID().toString();
        presence.update(Math.max(expiresAt, lastExpiry()));
        Draft draft = new Draft(owner, id, pkg, body, url, title, expiresAt);
        byPackage.put(pkg, draft);
        return details(draft, false).put("draftStaged", true).put("sent", false)
                .put("characterCount", body.codePointCount(0, body.length()));
    }

    synchronized JSONObject peek(String packageName, long nowMs) throws Exception {
        prune(nowMs);
        Draft draft = byPackage.get(validPackage(packageName));
        if (draft == null) return new JSONObject().put("available", false);
        return details(draft, true).put("available", true);
    }

    synchronized JSONObject consume(String draftId, String packageName, long nowMs) throws Exception {
        prune(nowMs);
        String pkg = validPackage(packageName);
        validateId(draftId);
        Draft draft = byPackage.get(pkg);
        JSONObject out = new JSONObject().put("draftId", draftId);
        if (draft == null || !draft.id().equals(draftId)) return out.put("consumed", false);
        remove(draft);
        return out.put("consumed", true).put("packageName", pkg);
    }

    synchronized JSONObject list(String owner, long nowMs) throws Exception {
        prune(nowMs);
        JSONArray drafts = new JSONArray();
        for (Draft draft : byPackage.values()) {
            if (owner == null || owner.equals(draft.owner())) drafts.put(details(draft, true));
        }
        return new JSONObject().put("drafts", drafts);
    }

    synchronized JSONObject discard(String owner, String draftId, long nowMs) throws Exception {
        prune(nowMs);
        validateId(draftId);
        Draft draft = byPackage.values().stream()
                .filter(d -> draftId.equals(d.id()) && (owner == null || owner.equals(d.owner())))
                .findFirst().orElse(null);
        if (draft != null) remove(draft);
        return new JSONObject().put("discarded", draft != null).put("draftId", draftId);
    }

    private void remove(Draft draft) {
        byPackage.remove(draft.packageName());
        try {
            presence.update(lastExpiry());
        } catch (Exception unavailable) {
            // The previous marker expires on its own. The authoritative draft is already removed.
        }
    }

    private long lastExpiry() {
        return byPackage.values().stream().mapToLong(Draft::expiresAtMs).max().orElse(0);
    }

    private static JSONObject details(Draft draft, boolean includeText) throws Exception {
        JSONObject out = new JSONObject().put("draftId", draft.id()).put("packageName", draft.packageName())
                .put("expiresAtMs", draft.expiresAtMs()).put("handoff", draft.targetUrl().isEmpty() ? "insert" : "copy");
        if (includeText) out.put("text", draft.text());
        if (!draft.targetUrl().isEmpty()) out.put("targetUrl", draft.targetUrl());
        if (!draft.label().isEmpty()) out.put("label", draft.label());
        return out;
    }

    private static void validateId(String id) throws IOException {
        if (id == null || !id.matches("[a-f0-9-]{36}")) throw new IOException("INVALID_DRAFT_ID");
    }

    private void prune(long nowMs) {
        byPackage.values().removeIf(d -> d.expiresAtMs() <= nowMs);
    }

    private static String validPackage(String packageName) throws IOException {
        if (packageName == null || packageName.length() > 200
                || !packageName.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))
            throw new IOException("INVALID_PACKAGE_NAME");
        if (packageName.equals("org.agentos.inputmethod")) throw new IOException("UNSUPPORTED_DRAFT_PACKAGE");
        if (SensitiveAppPolicy.isSensitivePackage(packageName)) throw new IOException("SENSITIVE_APP_REJECTED");
        return packageName;
    }

    private static String validText(String text) throws IOException {
        if (text == null || text.isBlank() || text.length() > MAX_TEXT_LENGTH)
            throw new IOException("INVALID_DRAFT_TEXT");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029')
                throw new IOException("INVALID_DRAFT_TEXT");
        }
        return text;
    }

    private static String validTargetUrl(String targetUrl) throws IOException {
        if (targetUrl == null || targetUrl.isBlank()) return "";
        String clean = targetUrl.trim();
        if (clean.length() > MAX_URL_LENGTH) throw new IOException("INVALID_DRAFT_TARGET_URL");
        try {
            URI uri = new URI(clean);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null)
                throw new IOException("INVALID_DRAFT_TARGET_URL");
        } catch (IOException e) { throw e; }
        catch (Exception invalid) { throw new IOException("INVALID_DRAFT_TARGET_URL"); }
        return clean;
    }

    private static String validLabel(String label) throws IOException {
        if (label == null || label.isBlank()) return "";
        String clean = label.replaceAll("[\\r\\n\\t]+", " ").trim();
        if (clean.length() > MAX_LABEL_LENGTH) throw new IOException("INVALID_DRAFT_LABEL");
        return clean;
    }
}

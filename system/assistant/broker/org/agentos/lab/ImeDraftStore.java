package org.agentos.lab;

import java.io.IOException;
import java.net.URI;
import java.util.*;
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

    private static final ImeDraftStore SHARED = new ImeDraftStore();

    static ImeDraftStore shared() { return SHARED; }

    record Draft(String id, String packageName, String text, String targetUrl, String label, long expiresAtMs) {}

    private final Map<String, Draft> byPackage = new LinkedHashMap<>();

    synchronized JSONObject stage(String packageName, String text, String targetUrl, String label, long nowMs) throws Exception {
        prune(nowMs);
        String pkg = validPackage(packageName);
        String body = validText(text);
        String url = validTargetUrl(targetUrl);
        String title = validLabel(label);
        if (!byPackage.containsKey(pkg) && byPackage.size() >= MAX_DRAFTS) {
            String oldest = byPackage.keySet().iterator().next();
            byPackage.remove(oldest);
        }
        String id = UUID.randomUUID().toString();
        long expiresAt = nowMs + DEFAULT_TTL_MS;
        Draft draft = new Draft(id, pkg, body, url, title, expiresAt);
        byPackage.remove(pkg);
        byPackage.put(pkg, draft);
        JSONObject out = new JSONObject()
                .put("draftStaged", true)
                .put("sent", false)
                .put("draftId", id)
                .put("packageName", pkg)
                .put("characterCount", body.codePointCount(0, body.length()))
                .put("expiresAtMs", expiresAt);
        if (!url.isEmpty()) out.put("targetUrl", url);
        if (!title.isEmpty()) out.put("label", title);
        return out;
    }

    synchronized JSONObject peek(String packageName, long nowMs) throws Exception {
        prune(nowMs);
        String pkg = validPackage(packageName);
        Draft draft = byPackage.get(pkg);
        if (draft == null) return new JSONObject().put("available", false);
        JSONObject out = new JSONObject()
                .put("available", true)
                .put("draftId", draft.id())
                .put("packageName", draft.packageName())
                .put("text", draft.text())
                .put("expiresAtMs", draft.expiresAtMs());
        if (!draft.targetUrl().isEmpty()) out.put("targetUrl", draft.targetUrl());
        if (!draft.label().isEmpty()) out.put("label", draft.label());
        return out;
    }

    synchronized JSONObject consume(String draftId, String packageName, long nowMs) throws Exception {
        prune(nowMs);
        String pkg = validPackage(packageName);
        if (draftId == null || !draftId.matches("[a-f0-9-]{36}")) throw new IOException("INVALID_DRAFT_ID");
        Draft draft = byPackage.get(pkg);
        if (draft == null || !draft.id().equals(draftId)) {
            return new JSONObject().put("consumed", false).put("draftId", draftId);
        }
        byPackage.remove(pkg);
        return new JSONObject().put("consumed", true).put("draftId", draftId).put("packageName", pkg);
    }

    synchronized JSONObject clear(String packageName) throws Exception {
        if (packageName == null || packageName.isBlank()) {
            int count = byPackage.size();
            byPackage.clear();
            return new JSONObject().put("cleared", count);
        }
        String pkg = validPackage(packageName);
        boolean removed = byPackage.remove(pkg) != null;
        return new JSONObject().put("cleared", removed ? 1 : 0).put("packageName", pkg);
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
            if (Character.isISOControl(c) && c != '\n' && c != '\t') throw new IOException("INVALID_DRAFT_TEXT");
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

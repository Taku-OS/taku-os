package org.agentos.lab;

import java.io.IOException;
import org.json.JSONObject;

public final class ImeDraftStoreTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError(msg);
    }

    private static void expectError(ThrowingRunnable action, String expectedCode) {
        checks++;
        try {
            action.run();
            throw new AssertionError("Expected error: " + expectedCode);
        } catch (IOException e) {
            if (!expectedCode.equals(e.getMessage())) {
                throw new AssertionError("Expected " + expectedCode + " but got " + e.getMessage());
            }
        } catch (Exception e) {
            throw new AssertionError("Unexpected exception: " + e, e);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        ImeDraftStore store = new ImeDraftStore();
        long t0 = 1_000_000L;

        // Stage, peek, and single-use consume for TikTok
        JSONObject staged = store.stage(
                "com.zhiliaoapp.musically",
                "Love this night view of the Eiffel Tower!",
                "https://www.tiktok.com/@creator/video/7400000000000000001",
                "TikTok comment",
                t0);
        check(staged.getBoolean("draftStaged"), "stage reports draftStaged=true");
        check(!staged.getBoolean("sent"), "stage never reports sent=true");
        String id = staged.getString("draftId");
        check(id.matches("[a-f0-9-]{36}"), "draftId is UUID");
        check(staged.getInt("characterCount") == "Love this night view of the Eiffel Tower!".length(), "characterCount matches");
        check(staged.getLong("expiresAtMs") == t0 + ImeDraftStore.DEFAULT_TTL_MS, "expiresAtMs uses default TTL");

        // Package isolation: unrelated app sees no draft
        JSONObject otherPeek = store.peek("com.example.other", t0 + 1000);
        check(!otherPeek.getBoolean("available"), "other package cannot read staged draft");

        // Target app peeks exact draft
        JSONObject peeked = store.peek("com.zhiliaoapp.musically", t0 + 1000);
        check(peeked.getBoolean("available"), "target package sees draft");
        check(peeked.getString("draftId").equals(id), "peek returns same draftId");
        check(peeked.getString("text").equals("Love this night view of the Eiffel Tower!"), "peek returns exact text");
        check(peeked.getString("targetUrl").equals("https://www.tiktok.com/@creator/video/7400000000000000001"), "peek preserves targetUrl");
        check(peeked.getString("label").equals("TikTok comment"), "peek preserves label");

        // Wrong draftId or wrong package cannot consume
        check(!store.consume("00000000-0000-0000-0000-000000000000", "com.zhiliaoapp.musically", t0 + 1000).getBoolean("consumed"),
                "mismatched draftId does not consume");
        check(!store.consume(id, "com.example.other", t0 + 1000).getBoolean("consumed"),
                "wrong package does not consume");

        // Exact consume succeeds once, second consume returns false
        JSONObject consumed = store.consume(id, "com.zhiliaoapp.musically", t0 + 2000);
        check(consumed.getBoolean("consumed"), "matching consume succeeds");
        check(!store.consume(id, "com.zhiliaoapp.musically", t0 + 2001).getBoolean("consumed"), "consume is single-use");
        check(!store.peek("com.zhiliaoapp.musically", t0 + 2002).getBoolean("available"), "consumed draft no longer available");

        // Expiration prunes draft
        store.stage("com.zhiliaoapp.musically", "Expiring draft", "", "", t0);
        check(!store.peek("com.zhiliaoapp.musically", t0 + ImeDraftStore.DEFAULT_TTL_MS).getBoolean("available"),
                "expired draft is pruned");

        // Clear specific package and clear all
        store.stage("com.example.one", "First", "", "", t0);
        store.stage("com.example.two", "Second", "", "", t0);
        check(store.clear("com.example.one").getInt("cleared") == 1, "clear removes matching package");
        check(store.clear("com.example.one").getInt("cleared") == 0, "clearing absent package returns 0");
        check(store.clear("").getInt("cleared") == 1, "blank clear removes remaining drafts");

        // Bounded eviction at MAX_DRAFTS
        for (int i = 0; i < ImeDraftStore.MAX_DRAFTS + 2; i++) {
            store.stage("com.example.app" + i, "Draft " + i, "", "", t0 + i);
        }
        check(!store.peek("com.example.app0", t0 + 100).getBoolean("available"), "oldest draft evicted beyond MAX_DRAFTS");
        check(!store.peek("com.example.app1", t0 + 100).getBoolean("available"), "second oldest evicted beyond MAX_DRAFTS");
        check(store.peek("com.example.app" + (ImeDraftStore.MAX_DRAFTS + 1), t0 + 100).getBoolean("available"),
                "newest draft retained");

        // Multiline and tabbed text allowed; control characters rejected
        JSONObject multiline = store.stage("com.example.notes", "Line 1\n\tLine 2", "", "Line\nlabel", t0);
        check(multiline.getString("label").equals("Line label"), "label newlines normalized to spaces");

        // Validation rejections
        expectError(() -> store.stage("badpkg", "hello", "", "", t0), "INVALID_PACKAGE_NAME");
        expectError(() -> store.stage("org.agentos.inputmethod", "hello", "", "", t0), "UNSUPPORTED_DRAFT_PACKAGE");
        expectError(() -> store.stage("com.onepassword.android", "hello", "", "", t0), "SENSITIVE_APP_REJECTED");
        expectError(() -> store.stage("com.paypal.android.p2pmobile", "hello", "", "", t0), "SENSITIVE_APP_REJECTED");
        expectError(() -> store.stage("com.example.ok", "   ", "", "", t0), "INVALID_DRAFT_TEXT");
        expectError(() -> store.stage("com.example.ok", "a".repeat(ImeDraftStore.MAX_TEXT_LENGTH + 1), "", "", t0), "INVALID_DRAFT_TEXT");
        expectError(() -> store.stage("com.example.ok", "bad\u0007bell", "", "", t0), "INVALID_DRAFT_TEXT");
        expectError(() -> store.stage("com.example.ok", "hello", "http://www.tiktok.com/video/1", "", t0), "INVALID_DRAFT_TARGET_URL");
        expectError(() -> store.stage("com.example.ok", "hello", "https://user:pass@www.tiktok.com/video/1", "", t0), "INVALID_DRAFT_TARGET_URL");
        expectError(() -> store.stage("com.example.ok", "hello", "", "x".repeat(ImeDraftStore.MAX_LABEL_LENGTH + 1), t0), "INVALID_DRAFT_LABEL");
        expectError(() -> store.consume("not-a-uuid", "com.example.ok", t0), "INVALID_DRAFT_ID");

        System.out.println("ImeDraftStoreTest: " + checks + " checks passed");
    }
}

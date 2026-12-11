package org.agentos.lab;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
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
        AtomicLong until = new AtomicLong();
        ImeDraftStore store = new ImeDraftStore(until::set);
        String owner = "task-one";
        long t0 = 1_000_000L;

        // Stage, peek, and single-use consume for TikTok
        JSONObject staged = store.stage(owner,
                "com.zhiliaoapp.musically",
                "Love this night view of the Eiffel Tower!",
                "https://www.tiktok.com/@creator/video/7400000000000000001",
                "TikTok comment",
                t0);
        check(staged.getBoolean("draftStaged"), "stage reports draftStaged=true");
        check(!staged.getBoolean("sent"), "stage never reports sent=true");
        check(staged.getString("handoff").equals("copy"), "target URL requires copy confirmation");
        check(until.get() == staged.getLong("expiresAtMs"), "publishes expiry marker");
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
        check(until.get() == 0, "last consumption clears presence");

        // Expiration prunes draft
        store.stage(owner, "com.example.expiring", "Expiring draft", "", "", t0);
        check(!store.peek("com.example.expiring", t0 + ImeDraftStore.DEFAULT_TTL_MS).getBoolean("available"),
                "expired draft is pruned");
        for (String pkg : new String[]{"com.zhiliaoapp.musically", "com.ss.android.ugc.trill"})
            expectError(() -> store.stage(owner, pkg, "TikTok draft", "", "", t0), "DRAFT_TARGET_URL_REQUIRED");

        JSONObject owned = store.stage(owner, "com.example.one", "First", "", "", t0);
        String draftId = owned.getString("draftId");
        check(owned.getString("handoff").equals("insert"), "a package-only draft can be inserted");
        check(store.list(owner, t0).getJSONArray("drafts").length() == 1, "owner can list its draft");
        check(store.list("other", t0).getJSONArray("drafts").length() == 0, "other chats cannot read the draft");
        check(!store.discard("other", draftId, t0).getBoolean("discarded"), "other chats cannot discard");
        expectError(() -> store.stage("other", "com.example.one", "Second", "", "", t0), "DRAFT_PACKAGE_BUSY");
        JSONObject replacement = store.stage(owner, "com.example.one", "Replacement", "", "", t0);
        check(!store.consume(draftId, "com.example.one", t0).getBoolean("consumed"), "old IME snapshot cannot consume a replacement");
        check(!store.discard(owner, draftId, t0).getBoolean("discarded"), "old agent ID cannot remove a replacement");
        check(store.discard(owner, replacement.getString("draftId"), t0).getBoolean("discarded"),
                "exact ID removes this conversation's draft");
        check(store.list(null, t0).getJSONArray("drafts").isEmpty(), "privileged diagnostic sees no drafts");

        for (int i = 0; i < ImeDraftStore.MAX_DRAFTS; i++) {
            store.stage(owner, "com.example.app" + i, "Draft " + i, "", "", t0 + i);
        }
        expectError(() -> store.stage(owner, "com.example.overflow", "New draft", "", "", t0), "DRAFT_STORE_FULL");
        check(store.peek("com.example.app0", t0 + 100).getBoolean("available"), "capacity never silently discards a user draft");

        // Use a fresh clock window after all earlier entries expired.
        long t1 = t0 + ImeDraftStore.DEFAULT_TTL_MS + 100;
        JSONObject line = store.stage(owner, "com.example.notes", "Line 1", "", "Line\nlabel", t1);
        check(line.getString("label").equals("Line label"), "label newlines normalize to spaces");
        for (String separator : new String[]{"\n", "\r", "\t", "\u2028", "\u2029"}) {
            expectError(() -> store.stage(owner, "com.example.notes", "Line 1" + separator + "Line 2", "", "", t1),
                    "INVALID_DRAFT_TEXT");
        }

        // Validation rejections
        expectError(() -> store.stage(owner, "badpkg", "hello", "", "", t0), "INVALID_PACKAGE_NAME");
        expectError(() -> store.stage(owner, "org.agentos.inputmethod", "hello", "", "", t0), "UNSUPPORTED_DRAFT_PACKAGE");
        expectError(() -> store.stage(owner, "com.onepassword.android", "hello", "", "", t0), "SENSITIVE_APP_REJECTED");
        expectError(() -> store.stage(owner, "com.paypal.android.p2pmobile", "hello", "", "", t0), "SENSITIVE_APP_REJECTED");
        expectError(() -> store.stage(owner, "com.example.ok", "   ", "", "", t0), "INVALID_DRAFT_TEXT");
        expectError(() -> store.stage(owner, "com.example.ok", "a".repeat(ImeDraftStore.MAX_TEXT_LENGTH + 1), "", "", t0), "INVALID_DRAFT_TEXT");
        expectError(() -> store.stage(owner, "com.example.ok", "bad\u0007bell", "", "", t0), "INVALID_DRAFT_TEXT");
        expectError(() -> store.stage(owner, "com.example.ok", "hello", "http://www.tiktok.com/video/1", "", t0), "INVALID_DRAFT_TARGET_URL");
        expectError(() -> store.stage(owner, "com.example.ok", "hello", "https://user:pass@www.tiktok.com/video/1", "", t0), "INVALID_DRAFT_TARGET_URL");
        expectError(() -> store.stage(owner, "com.example.ok", "hello", "", "x".repeat(ImeDraftStore.MAX_LABEL_LENGTH + 1), t0), "INVALID_DRAFT_LABEL");
        expectError(() -> store.consume("not-a-uuid", "com.example.ok", t0), "INVALID_DRAFT_ID");

        System.out.println("ImeDraftStoreTest: " + checks + " checks passed");
    }
}

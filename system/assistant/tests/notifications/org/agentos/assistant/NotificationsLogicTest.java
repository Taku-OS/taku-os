package org.agentos.assistant;

import java.util.ArrayList;
import java.util.List;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONObject;

public final class NotificationsLogicTest {
    private static final String TEST_HANDLE = "n_" + "a".repeat(32);
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static NotificationsLogic.Action action(int index, boolean reply, boolean ai, boolean invocable) {
        return new NotificationsLogic.Action(index, "Mark read", reply, "Write reply", ai, invocable, reply);
    }
    private static final class Fixture {
        String key = TEST_HANDLE, packageName = "org.chat", appName = "Chat";
        String tag = "private-tag", channelId = "private-channel", groupKey = "private-group";
        long generation = 1, time = 100;
        boolean ongoing, summary, secret, clearable = true;
        String[] text = {"Lunch plan", "Meet at noon", "Expanded lunch", "Work chat", "Lunch friends", "New chat"};
        List<NotificationsLogic.Message> messages = new ArrayList<>(List.of(new NotificationsLogic.Message("Alice", "Bring snacks", 99)));
        List<NotificationsLogic.Action> actions = new ArrayList<>(List.of(action(0, false, false, true), action(1, true, false, true)));
        List<String> extra = new ArrayList<>(List.of("Earlier conversation"));
        NotificationsLogic.Item item() {
            return new NotificationsLogic.Item(key, generation, packageName, appName, 1, tag, time, "msg", channelId,
                    groupKey, ongoing, clearable, summary, text[0], text[1], text[2], text[3], text[4], text[5],
                    messages, secret, actions, extra);
        }
    }
    private static void redacted(NotificationsLogic.Item item) throws Exception {
        check(item.otpRedacted(), "Marked sensitive");
        check(item.title().isEmpty() && item.text().isEmpty() && item.bigText().isEmpty() && item.subText().isEmpty()
                && item.conversationTitle().isEmpty() && item.tickerText().isEmpty(), "All content discarded at construction");
        check(item.tag().isEmpty() && item.channelId().isEmpty() && item.groupKey().isEmpty() && item.category().isEmpty(),
                "App-controlled metadata stripped on redacted item");
        check(item.messages().isEmpty() && item.actions().isEmpty() && item.extraText().isEmpty(), "Nested content discarded");
        for (String query : List.of("845291", "Lunch", "noon", "Alice", "snacks", "reply", "private", "Earlier"))
            check(!NotificationsLogic.matchesQuery(item, query), "No content/metadata search oracle: " + query);
        check(NotificationsLogic.matchesQuery(item, "ORG.CHAT") && NotificationsLogic.matchesQuery(item, "Chat"), "Only app identity remains searchable");
        JSONObject serialized = NotificationsStore.json(item);
        check(!serialized.has("tag") && !serialized.has("channelId") && !serialized.has("groupKey") && !serialized.has("category"),
                "Sensitive metadata omitted from JSON");
        String json = serialized.toString();
        check(!json.contains("845291") && !json.contains("Lunch") && !json.contains("Alice") && !json.contains("Earlier")
                && !json.contains("private-tag") && !json.contains("private-channel") && !json.contains("private-group"),
                "Serialization cannot recover content or stripped metadata");
        check(!item.toString().contains("845291") && !item.toString().contains("private-tag"), "Record diagnostics contain no secret/metadata");
        fails("NOTIFICATION_OTP_REDACTED", () -> NotificationsLogic.resolve(item, "act", 0));
        fails("NOTIFICATION_OTP_REDACTED", () -> NotificationsLogic.resolve(item, "reply", 1));
        check(NotificationsLogic.resolve(item, "dismiss", -1) == null, "Clearable secret can be dismissed");
    }
    private static NotificationsLogic.Page page(List<NotificationsLogic.Item> rows, String pkg, String query, boolean ongoing, boolean summary, boolean clearable, int limit, int offset) {
        return NotificationsLogic.list(rows, pkg, query, ongoing, summary, clearable, limit, offset);
    }
    public static void main(String[] args) throws Exception {
        for (int field = 0; field < 11; field++) {
            Fixture f = new Fixture(); String otp = "Verification code 845291";
            if (field < 6) f.text[field] = otp;
            if (field == 6) f.messages.add(new NotificationsLogic.Message(otp, "hello", 1));
            if (field == 7) f.messages.add(new NotificationsLogic.Message("Bob", otp, 1));
            if (field == 8) f.actions.add(new NotificationsLogic.Action(4, otp, false, "", false, true, false));
            if (field == 9) f.actions.add(new NotificationsLogic.Action(5, "Reply", true, "First input\n" + otp, false, true, true));
            if (field == 10) f.extra.add(otp);
            redacted(f.item());
        }
        // P0 #4: OTP appearing ONLY in tag, groupKey, channelId, or raw framework key.
        String otp = "Verification code 845291";
        Fixture tagOtp = new Fixture(); tagOtp.tag = otp; redacted(tagOtp.item());
        Fixture groupOtp = new Fixture(); groupOtp.groupKey = "grp|" + otp; redacted(groupOtp.item());
        Fixture channelOtp = new Fixture(); channelOtp.channelId = "chan_" + otp; redacted(channelOtp.item());
        String rawFrameworkKey = "0|org.chat|1|" + otp + "|10123";
        check(NotificationsLogic.matchesSensitiveMetadata(rawFrameworkKey, "plain", "plain", "plain"), "OTP ONLY in raw framework key detected");
        Fixture rawKeyOtp = new Fixture();
        rawKeyOtp.secret = NotificationsLogic.matchesSensitiveMetadata(rawFrameworkKey, rawKeyOtp.tag, rawKeyOtp.channelId, rawKeyOtp.groupKey);
        redacted(rawKeyOtp.item());
        check(!NotificationsLogic.matchesSensitiveMetadata("0|org.chat|1|lunch|10123", "lunch", "messages", "group-1"), "Ordinary metadata not flagged");

        // P0 #2 & #4: Irreversible opaque handle registry + monotonic generation tracking.
        NotificationsLogic.HandleRegistry registry = new NotificationsLogic.HandleRegistry();
        var live1 = registry.posted(rawFrameworkKey, "fp-1");
        check(live1.handle().matches("n_[0-9a-f]{32}") && !live1.handle().contains("845291") && !live1.handle().contains("org.chat"),
                "Irreversible opaque handle never leaks raw framework key or tag");
        check(live1.generation() == 1, "Initial generation");
        var updated = registry.posted(rawFrameworkKey, "fp-2");
        check(updated.handle().equals(live1.handle()) && updated.generation() == 2, "In-place update bumps generation");
        var syncedSame = registry.syncActive(List.of(new NotificationsLogic.HandleRegistry.ActiveSnapshot(rawFrameworkKey, "fp-2")));
        check(syncedSame.size() == 1 && syncedSame.get(0).handle().equals(live1.handle()) && syncedSame.get(0).generation() == 2, "Unchanged snapshot keeps generation");
        var syncedChanged = registry.syncActive(List.of(new NotificationsLogic.HandleRegistry.ActiveSnapshot(rawFrameworkKey, "fp-3")));
        check(syncedChanged.get(0).generation() == 3, "Changed fingerprint during active scan bumps generation");
        // Action-token equality: distinct wrapper instances with value equality keep generation; swapped target bumps generation; null entries safe.
        List<Object> tokens1 = new ArrayList<>(); tokens1.add(new String("pi-alice")); tokens1.add(null);
        List<Object> tokens1Unparceled = new ArrayList<>(); tokens1Unparceled.add(new String("pi-alice")); tokens1Unparceled.add(null);
        List<Object> tokensSwapped = new ArrayList<>(); tokensSwapped.add(new String("pi-bob")); tokensSwapped.add(null);
        var postedWithTokens = registry.posted(rawFrameworkKey, "fp-tok", tokens1);
        long tokGen = postedWithTokens.generation();
        var syncedSameTokens = registry.syncActive(List.of(new NotificationsLogic.HandleRegistry.ActiveSnapshot(rawFrameworkKey, "fp-tok", tokens1Unparceled)));
        check(syncedSameTokens.get(0).generation() == tokGen, "Fresh unparceled value-equal PendingIntent keeps generation stable");
        var syncedSwappedTokens = registry.syncActive(List.of(new NotificationsLogic.HandleRegistry.ActiveSnapshot(rawFrameworkKey, "fp-tok", tokensSwapped)));
        check(syncedSwappedTokens.get(0).generation() == tokGen + 1, "Swapped PendingIntent with identical title/fingerprint bumps generation");
        registry.removed(rawFrameworkKey);
        check(registry.lookupByHandle(live1.handle()) == null, "Removed notification invalidates old handle");
        var reposted = registry.posted(rawFrameworkKey, "fp-4");
        check(!reposted.handle().equals(live1.handle()) && reposted.generation() == tokGen + 2, "Re-posted notification mints fresh handle and higher generation");
        registry.clear();
        check(registry.lookupByHandle(reposted.handle()) == null, "Disconnect clears registry");

        // P0 #3 & P2-2: Fail-closed lockscreen VISIBILITY_PRIVATE / VISIBILITY_SECRET + channel lockscreen overrides.
        check(NotificationsLogic.effectiveVisibility(1, NotificationsLogic.VISIBILITY_NO_OVERRIDE) == 1, "No channel override keeps public");
        check(NotificationsLogic.effectiveVisibility(0, NotificationsLogic.VISIBILITY_NO_OVERRIDE) == 0, "No channel override keeps private");
        check(NotificationsLogic.effectiveVisibility(1, 0) == 0, "Channel private override tightens public");
        check(NotificationsLogic.effectiveVisibility(1, -1) == -1, "Channel secret override tightens public");
        check(NotificationsLogic.effectiveVisibility(0, 1) == 0, "Channel public never weakens private notification");
        check(NotificationsLogic.effectiveVisibility(-1, 1) == -1, "Channel public never weakens secret notification");
        check(NotificationsLogic.effectiveVisibility(1, 99) == -1, "Unknown channel visibility fails closed");
        check(NotificationsLogic.effectiveVisibility(99, 1) == -1, "Unknown notification visibility fails closed");
        check(NotificationsLogic.lockPolicy(false, true, NotificationsLogic.effectiveVisibility(1, -1), false) == NotificationsLogic.LockPolicy.UNLOCKED, "Unlocked ignores channel lockscreen override");
        check(NotificationsLogic.lockPolicy(true, true, NotificationsLogic.effectiveVisibility(1, 0), false) == NotificationsLogic.LockPolicy.LOCKED_REDACTED, "Locked enforces channel private override without publicVersion");
        check(NotificationsLogic.lockPolicy(true, true, NotificationsLogic.effectiveVisibility(1, 0), true) == NotificationsLogic.LockPolicy.LOCKED_PUBLIC_VERSION, "Locked enforces channel private override with publicVersion");
        check(NotificationsLogic.lockPolicy(true, true, NotificationsLogic.effectiveVisibility(1, -1), true) == NotificationsLogic.LockPolicy.LOCKED_REDACTED, "Locked enforces channel secret override");
        check(NotificationsLogic.lockPolicy(false, true, 0, false) == NotificationsLogic.LockPolicy.UNLOCKED, "Unlocked private allowed");
        check(NotificationsLogic.lockPolicy(true, true, 1, false) == NotificationsLogic.LockPolicy.LOCKED_PUBLIC, "Locked public allowed");
        check(NotificationsLogic.lockPolicy(true, true, 0, true) == NotificationsLogic.LockPolicy.LOCKED_PUBLIC_VERSION, "Locked private uses publicVersion");
        check(NotificationsLogic.lockPolicy(true, true, 0, false) == NotificationsLogic.LockPolicy.LOCKED_REDACTED, "Locked private without publicVersion redacted");
        check(NotificationsLogic.lockPolicy(true, true, -1, true) == NotificationsLogic.LockPolicy.LOCKED_REDACTED, "Locked secret always redacted");
        check(NotificationsLogic.lockPolicy(true, false, 1, true) == NotificationsLogic.LockPolicy.LOCKED_REDACTED, "Lockscreen hidden redacts all");
        check(NotificationsLogic.lockPolicy(true, true, 99, true) == NotificationsLogic.LockPolicy.LOCKED_REDACTED, "Unknown visibility fails closed");

        // P0 #1 & #2: Provider-side single-use UI confirmation vouchers bound to handle, generation, action, reply.
        String handle = live1.handle();
        JSONObject dismissParams = new JSONObject().put("tool", "taku_phone.notifications")
                .put("arguments", new JSONObject().put("action", "dismiss").put("key", handle).put("generation", 7));
        String dismissDecision = UiConfirmationVouchers.phoneApprovalDecision(dismissParams);
        check(dismissDecision.equals(SensitiveActionConfirmation.notificationDismissDecision(handle, 7)), "Dismiss voucher decision matches");
        String dismissVoucher = UiConfirmationVouchers.issue("card-d", "t1", "turn1", dismissDecision);
        JSONObject dismissConfirm = new JSONObject().put("confirmation",
                new JSONObject().put("key", "card-d").put("threadId", "t1").put("turnId", "turn1").put("voucher", dismissVoucher));
        fails("NOTIFICATIONS_CONFIRMATION_REQUIRED", () -> NotificationsStore.consumeConfirmation(new JSONObject(), dismissDecision));
        fails("NOTIFICATIONS_CONFIRMATION_REQUIRED", () -> NotificationsStore.consumeConfirmation(dismissConfirm,
                SensitiveActionConfirmation.notificationDismissDecision(handle, 8)));
        NotificationsStore.consumeConfirmation(dismissConfirm, dismissDecision);
        fails("NOTIFICATIONS_CONFIRMATION_REQUIRED", () -> NotificationsStore.consumeConfirmation(dismissConfirm, dismissDecision));

        JSONObject replyParams = new JSONObject().put("tool", "notifications")
                .put("arguments", new JSONObject().put("action", "reply").put("key", handle).put("generation", 7)
                        .put("actionIndex", 1).put("actionTitle", "Send reply").put("text", "  Hello  "));
        String replyDecision = UiConfirmationVouchers.phoneApprovalDecision(replyParams);
        String replyVoucher = UiConfirmationVouchers.issue("card-r", "t1", "turn1", replyDecision);
        JSONObject replyConfirm = new JSONObject().put("confirmation",
                new JSONObject().put("key", "card-r").put("threadId", "t1").put("turnId", "turn1").put("voucher", replyVoucher));
        fails("NOTIFICATIONS_CONFIRMATION_REQUIRED", () -> NotificationsStore.consumeConfirmation(replyConfirm,
                SensitiveActionConfirmation.notificationReplyDecision(handle, 7, 1, "Different button", "  Hello  ")));
        fails("NOTIFICATIONS_CONFIRMATION_REQUIRED", () -> NotificationsStore.consumeConfirmation(replyConfirm,
                SensitiveActionConfirmation.notificationReplyDecision(handle, 7, 1, "Send reply", "Different reply")));
        NotificationsStore.consumeConfirmation(replyConfirm, replyDecision);
        fails("NOTIFICATIONS_CONFIRMATION_REQUIRED", () -> NotificationsStore.consumeConfirmation(replyConfirm, replyDecision));

        Fixture secret = new Fixture(); secret.secret = true; redacted(secret.item()); // VISIBILITY_SECRET from the SDK adapter.
        Fixture split = new Fixture(); split.text[0] = "code"; split.text[1] = "845291"; redacted(split.item());
        for (String sample : List.of("取件码 845291", "認証コード 845291", "do not share", "Bearer abcdefghijklmnopqrstuvwxyz", "sk-abcdefghijklmnopqrstuvwxyz")) {
            Fixture f = new Fixture(); f.text[1] = sample; redacted(f.item());
        }
        Fixture ordinary = new Fixture(); var saved = ordinary.item();
        ordinary.messages.clear(); ordinary.actions.clear(); ordinary.extra.clear(); ordinary.text[0] = "changed";
        check(saved.messages().size() == 1 && saved.actions().size() == 2 && saved.title().equals("Lunch plan"), "Records own immutable snapshots");
        check(!saved.otpRedacted() && NotificationsLogic.matchesQuery(saved, "ALICE") && NotificationsLogic.matchesQuery(saved, "expanded"), "Normal content searchable");
        JSONObject ordinaryJson = NotificationsStore.json(saved);
        check(ordinaryJson.getLong("generation") == 1 && ordinaryJson.getString("tag").equals("private-tag"), "Ordinary JSON keeps metadata and generation");
        Fixture a = new Fixture(), b = new Fixture(), c = new Fixture(), d = new Fixture();
        a.key = "a"; b.key = "b"; c.key = "c"; d.key = "d";
        a.time = 300; b.time = 300; b.ongoing = true; b.clearable = false;
        c.time = 200; c.summary = true; d.packageName = "org.mail"; d.appName = "Mail";
        List<NotificationsLogic.Item> rows = List.of(d.item(), b.item(), c.item(), a.item());
        var first = page(rows, "", "", true, false, false, 2, 0);
        check(first.items().stream().map(NotificationsLogic.Item::key).toList().equals(List.of("a", "b")) && first.total() == 3 && first.nextOffset() == 2, "Newest first and stable key tie-break");
        var last = page(rows, "", "", true, false, false, 2, first.nextOffset());
        check(last.items().size() == 1 && last.items().get(0).key().equals("d") && last.nextOffset() == null, "Last page");
        check(page(rows, "", "", true, true, false, 50, Integer.MAX_VALUE).items().isEmpty(), "Offset does not overflow");
        check(page(rows, "", "", false, true, false, 50, 0).total() == 3, "Ongoing filter");
        check(page(rows, "", "", true, true, true, 50, 0).total() == 3, "Clearable filter");
        check(page(rows, "org.chat", "", true, true, false, 50, 0).total() == 3, "Exact package filter");
        check(page(rows, "org", "", true, true, false, 50, 0).total() == 0, "Package is not a prefix");
        check(page(rows, "", "MAIL", true, true, false, 50, 0).total() == 1, "App search");
        fails("INVALID_LIMIT", () -> page(rows, "", "", true, true, false, 0, 0));
        fails("INVALID_LIMIT", () -> page(rows, "", "", true, true, false, 51, 0));
        fails("INVALID_OFFSET", () -> page(rows, "", "", true, true, false, 20, -1));
        fails("NOTIFICATION_NOT_FOUND", () -> NotificationsLogic.resolve(null, "dismiss", -1));
        fails("NOTIFICATION_NOT_CLEARABLE", () -> NotificationsLogic.resolve(b.item(), "dismiss", -1));
        fails("INVALID_ACTION_INDEX", () -> NotificationsLogic.resolve(saved, "act", -1));
        fails("INVALID_ACTION_INDEX", () -> NotificationsLogic.resolve(saved, "act", 2));
        fails("ACTION_REQUIRES_REPLY", () -> NotificationsLogic.resolve(saved, "act", 1));
        fails("ACTION_NOT_REPLYABLE", () -> NotificationsLogic.resolve(saved, "reply", 0));
        check(NotificationsLogic.resolve(saved, "act", 0).index() == 0 && NotificationsLogic.resolve(saved, "reply", 1).hasReply(), "Valid actions");
        Fixture special = new Fixture(); special.actions = List.of(action(3, false, true, true), action(7, true, false, false));
        fails("ACTION_IS_AI_ACTION", () -> NotificationsLogic.resolve(special.item(), "act", 3));
        fails("ACTION_IS_AI_ACTION", () -> NotificationsLogic.resolve(special.item(), "reply", 3));
        fails("ACTION_NOT_INVOCABLE", () -> NotificationsLogic.resolve(special.item(), "reply", 7));
        Fixture summary = new Fixture(); summary.summary = true;
        fails("NOTIFICATION_NOT_CLEARABLE", () -> NotificationsLogic.resolve(summary.item(), "dismiss", -1));
        check(NotificationsLogic.replyIndex(new String[]{"choice"}, new boolean[]{false}) == -1, "Choice-only reply refused");
        check(NotificationsLogic.replyIndex(new String[]{"choice","text"}, new boolean[]{false,true}) == 1, "Only the text slot is targeted");
        check(NotificationsLogic.replyIndex(new String[]{"one","two"}, new boolean[]{true,true}) == -1, "Ambiguous reply refused");
        check(NotificationsLogic.replyIndex(new String[]{"one","one"}, new boolean[]{true,false}) == -1, "Duplicate result keys refused");
        Fixture dataOnly = new Fixture();
        dataOnly.actions = List.of(new NotificationsLogic.Action(0, "Upload attachment", true, "Image", false, true, false));
        fails("ACTION_REQUIRES_REPLY", () -> NotificationsLogic.resolve(dataOnly.item(), "act", 0));
        fails("ACTION_NOT_REPLYABLE", () -> NotificationsLogic.resolve(dataOnly.item(), "reply", 0));
        fails("NOTIFICATIONS_ACTION_UNSUPPORTED", () -> NotificationsLogic.resolve(saved, "unknown", 0));
        for (Object text : new Object[]{"", " \u00a0\n", "x".repeat(1001), "\0hello", "hi\0", "x\u202ey", "\ud800", "\udc00", "x\udb40\udc01y", 123})
            fails("INVALID_REPLY_TEXT", () -> NotificationsLogic.replyText(text));
        check(NotificationsLogic.replyText("  Hello\n😀  ").equals("  Hello\n😀  "), "Reply preserved exactly");
        check(NotificationsLogic.replyText("x".repeat(1000)).length() == 1000, "Reply limit inclusive");
        for (int uid : new int[]{0, 1000, 2000, 10042}) NativeAppAccess.enforceTrustedCaller(null, uid, "NOTIFICATIONS_PERMISSION_DENIED");
        for (int uid : new int[]{9999, 10000, 10123}) {
            try { NativeAppAccess.enforceTrustedCaller(null, uid, "NOTIFICATIONS_PERMISSION_DENIED"); throw new AssertionError("Untrusted UID"); }
            catch (SecurityException expected) { check(expected.getMessage().equals("NOTIFICATIONS_PERMISSION_DENIED"), "UID rejected"); }
        }
        System.out.println("NotificationsLogicTest: " + checks + " checks passed");
    }
}

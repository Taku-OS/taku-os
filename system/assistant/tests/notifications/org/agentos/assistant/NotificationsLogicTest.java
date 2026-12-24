package org.agentos.assistant;

import java.util.ArrayList;
import java.util.List;

public final class NotificationsLogicTest {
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
        String key = "private-key", packageName = "org.chat", appName = "Chat";
        long time = 100;
        boolean ongoing, summary, secret, clearable = true;
        String[] text = {"Lunch plan", "Meet at noon", "Expanded lunch", "Work chat", "Lunch friends", "New chat"};
        List<NotificationsLogic.Message> messages = new ArrayList<>(List.of(new NotificationsLogic.Message("Alice", "Bring snacks", 99)));
        List<NotificationsLogic.Action> actions = new ArrayList<>(List.of(action(0, false, false, true), action(1, true, false, true)));
        List<String> extra = new ArrayList<>(List.of("Earlier conversation"));
        NotificationsLogic.Item item() {
            return new NotificationsLogic.Item(key, packageName, appName, 1, "private-tag", time, "msg", "private-channel",
                    "private-group", ongoing, clearable, summary, text[0], text[1], text[2], text[3], text[4], text[5],
                    messages, secret, actions, extra);
        }
    }
    private static void redacted(NotificationsLogic.Item item) throws Exception {
        check(item.otpRedacted(), "Marked sensitive");
        check(item.title().isEmpty() && item.text().isEmpty() && item.bigText().isEmpty() && item.subText().isEmpty()
                && item.conversationTitle().isEmpty() && item.tickerText().isEmpty(), "All content discarded at construction");
        check(item.messages().isEmpty() && item.actions().isEmpty() && item.extraText().isEmpty(), "Nested content discarded");
        for (String query : List.of("845291", "Lunch", "noon", "Alice", "snacks", "reply", "private", "Earlier"))
            check(!NotificationsLogic.matchesQuery(item, query), "No content/metadata search oracle: " + query);
        check(NotificationsLogic.matchesQuery(item, "ORG.CHAT") && NotificationsLogic.matchesQuery(item, "Chat"), "Only app identity remains searchable");
        String json = NotificationsStore.json(item).toString();
        check(!json.contains("845291") && !json.contains("Lunch") && !json.contains("Alice") && !json.contains("Earlier"), "Serialization cannot recover content");
        check(!item.toString().contains("845291"), "Record diagnostics also contain no secret");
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
        Fixture secret = new Fixture(); secret.secret = true; redacted(secret.item()); // VISIBILITY_SECRET from the SDK adapter.
        Fixture split = new Fixture(); split.text[0] = "code"; split.text[1] = "845291"; redacted(split.item());
        for (String otp : List.of("取件码 845291", "認証コード 845291", "do not share", "Bearer abcdefghijklmnopqrstuvwxyz", "sk-abcdefghijklmnopqrstuvwxyz")) {
            Fixture f = new Fixture(); f.text[1] = otp; redacted(f.item());
        }
        Fixture ordinary = new Fixture(); var saved = ordinary.item();
        ordinary.messages.clear(); ordinary.actions.clear(); ordinary.extra.clear(); ordinary.text[0] = "changed";
        check(saved.messages().size() == 1 && saved.actions().size() == 2 && saved.title().equals("Lunch plan"), "Records own immutable snapshots");
        check(!saved.otpRedacted() && NotificationsLogic.matchesQuery(saved, "ALICE") && NotificationsLogic.matchesQuery(saved, "expanded"), "Normal content searchable");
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

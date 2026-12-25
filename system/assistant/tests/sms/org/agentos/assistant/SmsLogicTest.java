package org.agentos.assistant;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.agentos.lab.SmsConfirmation;
import org.json.JSONObject;

public final class SmsLogicTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | SecurityException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static SmsLogic.Message message(long id, long thread, long at, boolean read, String body) {
        return new SmsLogic.Message(id, thread, 1, "+12025550123", "Alice", at, read, body, false);
    }
    private static long ms(String date) { return Instant.parse(date).toEpochMilli(); }

    public static void main(String[] args) throws Exception {
        String[] otp = {"Your verification code is 739482", "验证码：739482", "您的取件码是739482", "Pickup code 739482",
                "Your login PIN is 739482", "登录码739482，请勿泄露", "one-time password: 739482", "認証コード: 739482",
                "Your verification\u00a0code: 7 3 9 4 8 2", "您的驗\u200b證\u200b碼是 7 3 9 4 8 2",
                "登入碼：７３９４８２", "動態碼 123 456", "安全碼 12-34-56", "確認碼 739 482", "校驗碼 739482",
                "Verifi\u2060cation\u202fcode: ７ ３ ９ ４ ８ ２", "Code: 123 456", "Code: 12-34-56"};
        for (String body : otp) {
            var row = message(1, 10, 100, false, body);
            check(row.otpRedacted() && row.body().isEmpty(), "OTP discarded before list/get/search: " + body);
            for (boolean raw : new boolean[]{true, false}) {
                JSONObject item = SmsStore.item(row, raw);
                check(item.getString("body").isEmpty() && item.getBoolean("otpRedacted")
                        && item.getString("redactedReason").equals("ONE_TIME_CODE") && !item.toString().contains("739482"), "List/get cannot expose OTP via raw opt-in");
            }
            check(!SmsLogic.matchesQuery(row, "739482") && !SmsLogic.matchesQuery(row, "739")
                    && !SmsLogic.matchesQuery(row, body), "Neither full body nor digit substring forms a search oracle");
            check(SmsLogic.matchesQuery(row, "ALICE") && SmsLogic.matchesQuery(row, "0123"), "OTP metadata remains searchable");
            var thread = SmsLogic.threads(List.of(message(2, 10, 50, true, "Earlier ordinary message"), row), "", false).get(0);
            JSONObject item = SmsStore.threadItem(thread, false);
            check(item.getString("latestSnippet").isEmpty() && item.getBoolean("latestOtpRedacted")
                    && item.getBoolean("otpRedacted") && item.getString("redactedReason").equals("ONE_TIME_CODE"), "Latest OTP thread redacted");
            for (String query : new String[]{"739482", "739", "7 3", "123 4", "12-34"}) {
                check(!SmsLogic.matches(row, null, 0, null, null, query, false), "List/search filters cannot reveal OTP substrings");
                check(SmsLogic.threads(List.of(row), query, false).isEmpty(), "Thread search excludes OTP body");
            }
        }
        for (String body : new String[]{"Call +1 202 555 0123 tomorrow", "Meet on 2026-12-24", "Scores: 7 3 9 4 8 2",
                "The code review is on 12-24-2026", "Call 123 4567 to discuss the code", "Lunch\u00a0at noon"}) {
            var ordinary = message(9, 90, 100, true, body);
            check(!ordinary.otpRedacted() && SmsLogic.matchesQuery(ordinary, body), "Ordinary messages stay searchable: " + body);
            check(SmsLogic.threads(List.of(ordinary), body, false).size() == 1, "Ordinary thread remains searchable");
        }
        var a = message(1, 10, 10, true, "Lunch at noon");
        var b = message(2, 10, 20, false, "See you soon");
        var c = message(3, 11, 20, false, "Meet tomorrow");
        var d = message(4, 10, 20, false, "Newest tie");
        List<SmsLogic.Message> rows = new ArrayList<>(List.of(a, b, c, d)); rows.sort(SmsLogic.NEWEST_FIRST);
        check(rows.stream().map(SmsLogic.Message::messageId).toList().equals(List.of(4L, 3L, 2L, 1L)), "DATE DESC ID DESC");
        var threads = SmsLogic.threads(rows, "", false);
        check(threads.get(0).latest().threadId() == 11 && threads.get(1).latest().messageId() == 4, "Thread DATE DESC threadId DESC, message ID tie break");
        check(threads.get(1).messageCount() == 3 && threads.get(1).unreadCount() == 2, "Thread counts include all messages in scope");
        var matched = SmsLogic.threads(rows, "lunch", true);
        check(matched.size() == 1 && matched.get(0).latest().messageId() == 4 && matched.get(0).messageCount() == 3, "Thread search preserves actual latest and whole-thread counts");
        check(SmsLogic.matches(a, 10L, 1, 10L, 20L, "LUNCH", false), "Combined filters, lower inclusive");
        check(!SmsLogic.matches(a, 11L, 0, null, null, "", false)
                && !SmsLogic.matches(a, null, 2, null, null, "", false)
                && !SmsLogic.matches(a, null, 0, null, null, "", true)
                && !SmsLogic.matches(a, null, 0, 0L, 10L, "", false), "Thread/type/unread/upper-exclusive filters");
        check(SmsLogic.matches(a, null, 0, null, null, "noon", false), "No default time cutoff");
        var page = SmsLogic.page(rows, 2, 1);
        check(page.total() == 4 && page.items().get(0).messageId() == 3 && page.nextOffset() == 3, "Accurate total/paging");
        check(SmsLogic.page(rows, 2, 3).nextOffset() == null && SmsLogic.page(rows, 20, Integer.MAX_VALUE).items().isEmpty(), "Last page/offset overflow");
        fails("INVALID_LIMIT", () -> SmsLogic.page(rows, 51, 0));
        fails("INVALID_OFFSET", () -> SmsLogic.page(rows, 20, -1));
        var longSnippet = SmsLogic.threads(List.of(message(1, 1, 0, true, "x".repeat(159) + "😀tail")), "", false).get(0).latestSnippet();
        check(longSnippet.length() == 159, "Snippet clips without a split surrogate");
        check(SmsLogic.threads(List.of(message(1, 1, 0, true, "x".repeat(200))), "", false).get(0).latestSnippet().length() == 160, "160-char snippet");
        JSONObject item = SmsStore.item(a, false);
        check(!item.has("address") && item.getString("addressMasked").equals("****0123") && item.getString("addressSuffix").equals("0123")
                && item.getBoolean("contactKnown") && !item.has("redactedReason") && !item.getBoolean("otpRedacted"), "Default address masking and non-OTP fields");
        check(SmsStore.item(a, true).getString("address").equals(a.address()), "Explicit raw address");
        for (int i = 0; i <= 6; i++) check(SmsLogic.type(" " + SmsLogic.typeName(i).toUpperCase() + " ") == i, "Type normalization " + i);
        fails("INVALID_SMS_TYPE", () -> SmsLogic.type("inbound"));
        fails("INVALID_SMS_TYPE", () -> SmsLogic.type(null));
        check(SmsLogic.body(" \u3000hello\n ").equals("hello") && SmsLogic.body("😀 hello").equals("😀 hello"), "Unicode whitespace and valid body");
        check(SmsLogic.body("x".repeat(1000)).length() == 1000, "1000-char maximum");
        for (Object body : new Object[]{JSONObject.NULL, 12, "", " \u3000\n", "x".repeat(1001), "\0abc", "abc\0", "abc\u202e", "abc\u2066", "a\u200fb", "\ud800", "\udc00"})
            fails("INVALID_SMS_BODY", () -> SmsLogic.body(body));
        check(SmsConfirmation.address(" +1 (202) 555-0123 ").equals("+12025550123"), "Canonical recipient");
        for (Object address : new Object[]{JSONObject.NULL, "", "tel:123", "123;456", "*123#", "-1", "++123", "abc", "123\0", "1".repeat(33)})
            fails("INVALID_SMS_ADDRESS", () -> SmsConfirmation.address(address));

        ZoneId zone = ZoneId.of("Asia/Shanghai"); long now = ms("2026-12-24T16:01:00Z");
        check(SmsStore.window(new JSONObject(), zone, now) == null, "Default history unbounded");
        var today = SmsStore.window(new JSONObject().put("preset", "today"), zone, now);
        check(today.from() == ms("2026-12-24T16:00:00Z") && today.to() == ms("2026-12-25T16:00:00Z"), "Local today");
        var yesterday = SmsStore.window(new JSONObject().put("preset", "yesterday"), zone, now);
        check(yesterday.from() == ms("2026-12-23T16:00:00Z") && yesterday.to() == today.from(), "Local yesterday");
        var week = SmsStore.window(new JSONObject().put("preset", "last_7_days"), zone, now);
        check(week.from() == ms("2026-12-18T16:00:00Z") && week.to() == today.to(), "Last seven calendar days");
        var dst = SmsStore.window(new JSONObject().put("preset", "today"), ZoneId.of("America/New_York"), ms("2026-03-08T16:00:00Z"));
        check(dst.to() - dst.from() == 23 * 3_600_000L, "DST calendar day");
        fails("INVALID_TIME_RANGE", () -> SmsStore.window(new JSONObject().put("from", 1), zone, now));
        fails("INVALID_TIME_RANGE", () -> SmsStore.window(new JSONObject().put("from", 1).put("to", 2).put("preset", "today"), zone, now));
        fails("INVALID_PRESET", () -> SmsStore.window(new JSONObject().put("preset", "week"), zone, now));
        check(NativeAppAccess.parseLimit(new JSONObject(), 20, 50) == 20 && NativeAppAccess.parseOffset(new JSONObject()) == 0, "Pagination defaults");
        for (Object limit : new Object[]{0, -1, 51, "20", 1.5, JSONObject.NULL})
            fails("INVALID_LIMIT", () -> NativeAppAccess.parseLimit(new JSONObject().put("limit", limit), 20, 50));
        for (Object offset : new Object[]{-1, "0", 1.5, JSONObject.NULL, Long.MAX_VALUE})
            fails("INVALID_OFFSET", () -> NativeAppAccess.parseOffset(new JSONObject().put("offset", offset)));
        for (Object id : new Object[]{0, -1, "1", 1.5, JSONObject.NULL}) fails("INVALID_MESSAGE_ID", () -> SmsStore.id(id, "INVALID_MESSAGE_ID"));
        fails("INVALID_QUERY", () -> SmsStore.call(null, "search", new JSONObject().put("query", " \u3000")));
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsStore.call(null, "send", new JSONObject()));
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsStore.call(null, "send", new JSONObject().put("confirmation", new JSONObject().put("voucher", "forged"))));
        for (int uid : new int[]{0, 1000, 2000, 10042}) NativeAppAccess.enforceTrustedCaller(null, uid, "SMS_PERMISSION_DENIED");
        fails("SMS_PERMISSION_DENIED", () -> NativeAppAccess.enforceTrustedCaller(null, 10001, "SMS_PERMISSION_DENIED"));

        String address = "+12025550123", body = "See you at noon";
        JSONObject params = new JSONObject().put("tool", "taku_phone.sms").put("arguments", new JSONObject().put("action", "send").put("address", address).put("body", body));
        String decision = UiConfirmationVouchers.smsDecision(params);
        check(decision.equals(SmsConfirmation.decision(address, body)), "UI and execution bind identically");
        String voucher = UiConfirmationVouchers.issue("sms-card", "thread", "turn", decision);
        JSONObject confirmation = new JSONObject().put("key", "sms-card").put("threadId", "thread").put("turnId", "turn").put("voucher", voucher);
        JSONObject request = new JSONObject().put("confirmation", confirmation);
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsStore.consumeConfirmation(request, "+12025550999", body));
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsStore.consumeConfirmation(request, address, body + "!"));
        confirmation.put("turnId", "other");
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsStore.consumeConfirmation(request, address, body));
        confirmation.put("turnId", "turn").put("voucher", "forged");
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsStore.consumeConfirmation(request, address, body));
        confirmation.put("voucher", voucher);
        SmsStore.consumeConfirmation(request, address, body); check(true, "Exact UI confirmation accepted once");
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsStore.consumeConfirmation(request, address, body));
        confirmation.put("voucher", UiConfirmationVouchers.issue("sms-card", "thread", "turn", "confirm"));
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsStore.consumeConfirmation(request, address, body));
        check(UiConfirmationVouchers.smsDecision(new JSONObject().put("tool", "sms_fake")) == null, "No tool prefix trust");
        params.getJSONObject("arguments").put("contactId", 42);
        fails("SMS_CONFIRMATION_REQUIRED", () -> UiConfirmationVouchers.smsDecision(params));
        System.out.println("SmsLogicTest: " + checks + " checks passed");
    }
}

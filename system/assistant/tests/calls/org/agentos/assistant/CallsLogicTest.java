package org.agentos.assistant;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

public final class CallsLogicTest {
    private static int checks;
    private static void check(boolean value, String message) {
        checks++; if (!value) throw new AssertionError(message);
    }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | SecurityException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static long ms(String value) { return Instant.parse(value).toEpochMilli(); }
    private static void window(String input, String zone, String now, String from, String to) throws Exception {
        var result = NativeAppAccess.resolveTimeWindow(new JSONObject(input), ZoneId.of(zone), ms(now), "today");
        check(result.from() == ms(from) && result.to() == ms(to), "Local day window: " + input + " " + zone);
    }
    private static CallsLogic.Call call(long id, int type, String number, int presentation, String name, String at, boolean read) {
        return new CallsLogic.Call(id, type, number, presentation, name, ms(at), 0, read, !read);
    }

    public static void main(String[] args) throws Exception {
        window("{}", "Asia/Shanghai", "2026-12-24T16:01:00Z", "2026-12-24T16:00:00Z", "2026-12-25T16:00:00Z");
        window("{\"preset\":\"yesterday\"}", "Asia/Shanghai", "2026-12-24T16:01:00Z", "2026-12-23T16:00:00Z", "2026-12-24T16:00:00Z");
        window("{\"preset\":\"last_7_days\"}", "Asia/Shanghai", "2026-01-01T01:00:00Z", "2025-12-25T16:00:00Z", "2026-01-01T16:00:00Z");
        window("{\"preset\":\"today\"}", "America/New_York", "2026-03-08T16:00:00Z", "2026-03-08T05:00:00Z", "2026-03-09T04:00:00Z");
        window("{}", "America/New_York", "2026-11-01T17:00:00Z", "2026-11-01T04:00:00Z", "2026-11-02T05:00:00Z");
        window("{\"preset\":\"yesterday\"}", "America/New_York", "2026-03-09T16:00:00Z", "2026-03-08T05:00:00Z", "2026-03-09T04:00:00Z");
        window("{\"preset\":\"last_7_days\"}", "America/New_York", "2026-03-10T16:00:00Z", "2026-03-04T05:00:00Z", "2026-03-11T04:00:00Z");
        window("{}", "UTC", "2026-12-24T00:00:00Z", "2026-12-24T00:00:00Z", "2026-12-25T00:00:00Z");
        for (String input : new String[]{"{\"preset\":\"today\",\"from\":0,\"to\":1}", "{\"from\":0}", "{\"to\":1}",
                "{\"from\":1,\"to\":1}", "{\"from\":2,\"to\":1}", "{\"from\":\"0\",\"to\":1}",
                "{\"from\":0.5,\"to\":1}", "{\"from\":null,\"to\":1}", "{\"from\":0,\"to\":31622400001}",
                "{\"from\":-9223372036854775808,\"to\":9223372036854775807}"})
            fails("INVALID_TIME_RANGE", () -> NativeAppAccess.resolveTimeWindow(new JSONObject(input), ZoneId.of("UTC"), 0, "today"));
        for (Object preset : new Object[]{"week", "", 2, JSONObject.NULL})
            fails("INVALID_PRESET", () -> NativeAppAccess.resolveTimeWindow(new JSONObject().put("preset", preset), ZoneId.of("UTC"), 0, "today"));
        check(NativeAppAccess.resolveTimeWindow(new JSONObject("{\"from\":0,\"to\":31622400000}"), ZoneId.of("UTC"), 0, "today").to() == 31622400000L, "366 days allowed");

        String[] names = {"all", "incoming", "outgoing", "missed", "rejected", "blocked"};
        int[] types = {0, 1, 2, 3, 5, 6};
        for (int i = 0; i < names.length; i++) check(CallsLogic.type(names[i]) == types[i], "Type " + names[i]);
        check(CallsLogic.type(" MISSED ") == 3, "Case and whitespace normalization");
        fails("INVALID_CALL_TYPE", () -> CallsLogic.type("unread"));
        fails("INVALID_CALL_TYPE", () -> CallsLogic.type(null));
        var a = call(1, 3, "+1 (202) 555-0123", 1, " Alice ", "2026-12-24T09:00:00Z", true);
        var b = call(2, 3, "+12025550123", 1, "Alice", "2026-12-24T10:00:00Z", false);
        var c = call(3, 3, "+442055550123", 1, "Bob", "2026-12-24T10:00:00Z", false);
        var rejected = call(4, 5, "123", 1, "", "2026-12-24T09:00:00Z", false);
        var blocked = call(5, 6, "123", 1, "", "2026-12-24T09:00:00Z", false);
        long from = ms("2026-12-24T09:00:00Z"), to = ms("2026-12-24T11:00:00Z");
        check(CallsLogic.matches(a, 3, from, to, "ALICE", false), "Read missed call is included and resolved name match is case-insensitive");
        check(!CallsLogic.matches(a, 3, from, to, "", true) && CallsLogic.matches(b, 3, from, to, "", true), "Unread-only is opt-in");
        check(!CallsLogic.matches(rejected, 3, from, to, "", false) && !CallsLogic.matches(blocked, 3, from, to, "", false), "Rejected/blocked are not missed");
        check(CallsLogic.matches(a, 0, from, to, "555", false), "Number substring search");
        check(!CallsLogic.matches(a, 0, from + 1, to, "", false) && !CallsLogic.matches(b, 0, from, b.dateMs(), "", false), "Half-open range");
        List<CallsLogic.Call> sorted = new ArrayList<>(List.of(a, b, c)); sorted.sort(CallsLogic.NEWEST_FIRST);
        var page = CallsLogic.page(sorted, 3, 0, ZoneId.of("Asia/Shanghai"));
        check(page.items().size() == 3 && page.summary().size() == 2, "All individual missed calls survive grouping");
        check(page.summary().get(0).latest().callId() == 3 && page.summary().get(1).latest().callId() == 2, "Date DESC, ID DESC summary order");
        check(page.summary().get(1).callIds().equals(List.of(2L, 1L)), "Duplicate calls retain IDs, formatted number grouping");
        check(page.summary().get(1).times().equals(List.of("18:00", "17:00")), "Summary local HH:mm");
        check(page.nextOffset() == null, "No next offset at end");
        check(CallsLogic.page(sorted, 2, 4, ZoneId.of("UTC")).nextOffset() == 6, "Lookahead and offset");
        check(CallsLogic.page(List.of(), 20, 99, ZoneId.of("UTC")).items().isEmpty(), "Past-end page");
        check(CallsLogic.page(List.of(rejected, blocked), 20, 0, ZoneId.of("UTC")).summary().isEmpty(), "Only missed calls summarized");
        check(CallsLogic.page(sorted, 2, Integer.MAX_VALUE, ZoneId.of("UTC")).nextOffset() == null, "No offset overflow");

        for (int presentation : new int[]{2, 3, 4, 9}) {
            var hidden = call(10 + presentation, 3, "+12025550123", presentation, "Leaked cached name", "2026-12-24T10:00:00Z", false);
            check(hidden.number().isEmpty() && !hidden.contactKnown(), "Restricted identity stripped: " + presentation);
            check(!CallsLogic.matches(hidden, 3, from, to, "0123", false), "Restricted identity not searchable");
            JSONObject item = CallsStore.item(hidden, true);
            check(item.getString("number").isEmpty() && item.getString("numberSuffix").isEmpty()
                    && item.getString("numberMasked").isEmpty() && item.getString("contactName").isEmpty(), "Raw opt-in cannot expose hidden identity");
        }
        check(CallsLogic.presentation(1).equals("allowed") && CallsLogic.presentation(2).equals("restricted")
                && CallsLogic.presentation(3).equals("unknown") && CallsLogic.presentation(4).equals("payphone"), "Presentation mapping");
        var hidden1 = call(10, 3, "-1", 2, "", "2026-12-24T10:00:00Z", false);
        var hidden2 = call(11, 3, "-1", 2, "", "2026-12-24T09:00:00Z", false);
        check(CallsLogic.page(List.of(hidden1, hidden2), 20, 0, ZoneId.of("UTC")).summary().size() == 2, "Anonymous callers are not merged");
        JSONObject item = CallsStore.item(a, false);
        check(item.length() == 12 && !item.has("number") && item.getString("contactName").equals("Alice")
                && item.getString("numberMasked").equals("****0123") && item.getString("numberSuffix").equals("0123"), "Default item fields and privacy");
        check(CallsStore.item(a, true).getString("number").equals(a.number()), "Explicit raw opt-in");
        check(item.getString("dateIso").equals("2026-12-24T09:00:00Z") && item.getBoolean("isRead"), "ISO and read state");
        for (String raw : new String[]{"", "abc", "---"}) check(NativeAppAccess.maskPhoneNumber(raw).isEmpty() && NativeAppAccess.phoneSuffix(raw).isEmpty(), "Non-digits safe");
        check(NativeAppAccess.maskPhoneNumber(null).isEmpty() && NativeAppAccess.phoneSuffix(null).isEmpty(), "Null safe");
        check(NativeAppAccess.maskPhoneNumber("12").equals("**") && NativeAppAccess.phoneSuffix("12").equals("12"), "Short number safe");

        check(NativeAppAccess.parseLimit(new JSONObject(), 20, 50) == 20 && NativeAppAccess.parseOffset(new JSONObject()) == 0, "Pagination defaults");
        check(NativeAppAccess.parseLimit(new JSONObject().put("limit", 50), 20, 50) == 50, "Max limit");
        for (Object value : new Object[]{0, -1, 51, 1.5, "20", JSONObject.NULL, Long.MAX_VALUE})
            fails("INVALID_LIMIT", () -> NativeAppAccess.parseLimit(new JSONObject().put("limit", value), 20, 50));
        for (Object value : new Object[]{-1, 1.5, "0", JSONObject.NULL, Long.MAX_VALUE})
            fails("INVALID_OFFSET", () -> NativeAppAccess.parseOffset(new JSONObject().put("offset", value)));
        fails("INVALID_ARGUMENT", () -> NativeAppAccess.flag(new JSONObject().put("unreadOnly", "false"), "unreadOnly"));
        for (Object value : new Object[]{0, -1, 1.5, "1", JSONObject.NULL}) fails("INVALID_CALL_ID", () -> CallsStore.callId(value));
        check(CallsStore.callIds(new JSONObject().put("callIds", new JSONArray().put(1).put(1).put(2))).size() == 2, "Duplicate IDs update once");
        for (JSONObject input : List.of(new JSONObject(), new JSONObject().put("callIds", new JSONArray()),
                new JSONObject().put("callIds", "1"), new JSONObject().put("callId", 1).put("callIds", new JSONArray().put(2))))
            fails("INVALID_CALL_IDS", () -> CallsStore.callIds(input));
        JSONArray tooMany = new JSONArray(); for (int i = 1; i <= 51; i++) tooMany.put(i);
        fails("INVALID_CALL_IDS", () -> CallsStore.callIds(new JSONObject().put("callIds", tooMany)));
        check(CallsLogic.dialableNumber(" +1 (202) 555-0123 ").equals("+12025550123"), "Dial formatting removed");
        for (String raw : new String[]{"", "abc", "tel:123", "12;34", "*123#", "+", "12+34", "-1", "123\u0000", "1".repeat(33)})
            fails("INVALID_PHONE_NUMBER", () -> CallsLogic.dialableNumber(raw));

        for (String number : new String[]{"911", "112", "999", "110", "119", "120", "122", "000", "118", "911123", "+112"})
            check(CallsLogic.emergencyPrefix(number), "Conservative emergency block: " + number);
        check(!CallsLogic.emergencyPrefix("+12025550123"), "Ordinary international number is not a prefix");
        fails("CALLS_CONFIRMATION_REQUIRED", () -> CallsStore.call(null,"place_call",new JSONObject().put("number","+12025550123")));
        JSONObject frozen = new JSONObject().put("number","+12025550123").put("contactName","Alice");
        String decision = UiConfirmationVouchers.phoneApprovalDecision(new JSONObject().put("tool","taku_phone.calls")
                .put("arguments",new JSONObject(frozen.toString()).put("action","place_call")));
        String voucher = UiConfirmationVouchers.issue("call-card","thread","turn",decision);
        frozen.put("confirmation",new JSONObject().put("key","call-card").put("threadId","thread").put("turnId","turn").put("voucher",voucher));
        for (Object[] mutation : new Object[][]{{"number","+12025550999"},{"contactName","Mallory"},{"callId",42}})
            fails("CALLS_CONFIRMATION_REQUIRED", () -> CallsStore.consumeCallConfirmation(new JSONObject(frozen.toString()).put((String)mutation[0],mutation[1])));
        JSONObject wrongTurn = new JSONObject(frozen.toString());wrongTurn.getJSONObject("confirmation").put("turnId","other");
        fails("CALLS_CONFIRMATION_REQUIRED", () -> CallsStore.consumeCallConfirmation(wrongTurn));
        CallsStore.consumeCallConfirmation(frozen);
        fails("CALLS_CONFIRMATION_REQUIRED", () -> CallsStore.consumeCallConfirmation(frozen));
        fails("CALLS_CONFIRMATION_REQUIRED", () -> CallsStore.call(null,"place_call",frozen)); // No Context/Telecom access even on replay.
        check(NativeAppAccess.parseRequest(null, 32).length() == 0 && NativeAppAccess.parseRequest("{}", 32).length() == 0, "Empty request defaults");
        for (String raw : new String[]{"", "{", "[]", "null", "{} trailing", "{\"x\":}"}) fails("INVALID_JSON", () -> NativeAppAccess.parseRequest(raw, 32));
        fails("REQUEST_TOO_LARGE", () -> NativeAppAccess.parseRequest(" ".repeat(33), 32));
        check(NativeAppAccess.ok(new JSONObject().put("x", 1)).getJSONObject("result").getInt("x") == 1, "Success envelope");
        check(!NativeAppAccess.error("INVALID_QUERY", "Invalid query").getBoolean("ok"), "Error envelope");
        fails("RESULT_TOO_LARGE_NARROW_QUERY", () -> NativeAppAccess.ok(new JSONObject().put("x", "中".repeat(150_000))));
        fails("RESULT_TOO_LARGE_NARROW_QUERY", () -> NativeAppAccess.error("X", "中".repeat(150_000)));
        for (int uid : new int[]{0, 1000, 2000, 10042}) NativeAppAccess.enforceTrustedCaller(null, uid, "CALLS_PERMISSION_DENIED");
        for (int uid : new int[]{-1, 10001, 11000}) fails("CALLS_PERMISSION_DENIED", () -> NativeAppAccess.enforceTrustedCaller(null, uid, "CALLS_PERMISSION_DENIED"));
        System.out.println("CallsLogicTest: " + checks + " checks passed");
    }
}

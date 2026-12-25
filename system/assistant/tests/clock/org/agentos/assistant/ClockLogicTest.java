package org.agentos.assistant;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

public final class ClockLogicTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | SecurityException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static ClockLogic.Settings create(String json) throws Exception { return ClockLogic.create(ClockStore.values(new JSONObject(json))); }
    private static ClockLogic.Alarm alarm(long id, int hour, int minutes, boolean enabled, String label) {
        return new ClockLogic.Alarm(id, new ClockLogic.Settings(hour, minutes, label, 0, true, enabled), false, List.of());
    }

    public static void main(String[] args) throws Exception {
        ClockLogic.Settings defaults = create("{\"hour\":0,\"minutes\":0}");
        check(defaults.equals(new ClockLogic.Settings(0, 0, "", 0, true, true)), "Create defaults");
        check(ClockLogic.timeFormatted(defaults).equals("00:00"), "Midnight formatting");
        check(ClockLogic.timeFormatted(create("{\"hour\":23,\"minutes\":59}")).equals("23:59"), "Maximum time");
        for (Object value : new Object[]{-1, 24, Long.MAX_VALUE, "7", 7.0, JSONObject.NULL, true})
            fails("INVALID_HOUR", () -> ClockLogic.create(Map.of("hour", value, "minutes", 0)));
        for (Object value : new Object[]{-1, 60, Long.MAX_VALUE, "30", 30.0, JSONObject.NULL, false})
            fails("INVALID_MINUTES", () -> ClockLogic.create(Map.of("hour", 7, "minutes", value)));
        fails("INVALID_HOUR", () -> create("{\"minutes\":0}"));
        fails("INVALID_MINUTES", () -> create("{\"hour\":0}"));
        for (String field : new String[]{"vibrate", "enabled"}) for (Object value : new Object[]{0, 1, "false", JSONObject.NULL})
            fails("INVALID_ARGUMENT", () -> ClockLogic.update(defaults, Map.of(field, value)));
        ClockLogic.Settings patch = ClockLogic.update(defaults, Map.of("label", "  Breakfast  ", "enabled", false, "vibrate", false));
        check(patch.label().equals("  Breakfast  ") && !patch.enabled() && !patch.vibrate() && patch.hour() == 0, "Exact labels and partial merge");
        check(ClockLogic.update(patch, Map.of("label", "")).label().isEmpty(), "Explicit clearing");
        fails("INVALID_ARGUMENT", () -> ClockLogic.update(defaults, Map.of()));
        fails("INVALID_ARGUMENT", () -> ClockLogic.update(defaults, Map.of("alarmId", 1)));
        for (Object label : new Object[]{"x".repeat(201), "a\nb", "a\tb", "a\u0000b", "a\u007fb", "a\u202eb", "a\u2066b", 42, JSONObject.NULL})
            fails("INVALID_LABEL", () -> ClockLogic.update(defaults, Map.of("label", label)));
        check(ClockLogic.update(defaults, Map.of("label", "x".repeat(200))).label().length() == 200, "Label boundary");

        String[] names = {"mon", "tue", "wed", "thu", "fri", "sat", "sun"};
        int[] calendar = {Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY};
        for (int i = 0; i < names.length; i++) {
            int mask = 1 << i;
            check(ClockLogic.daysMask(List.of(names[i])) == mask, "Exact weekday bit " + names[i]);
            check(ClockLogic.days(mask).equals(List.of(names[i])), "Weekday formatting " + names[i]);
            check(ClockLogic.calendarDays(mask).equals(List.of(calendar[i])), "Calendar constant " + names[i]);
        }
        check(ClockLogic.daysMask(List.of("MON", "fri", "Mon", "TUE", "wed", "THU")) == 31, "Case folding and deduplication");
        check(ClockLogic.daysMask(List.of("sun", "sat")) == 96, "Weekend mask, Sunday is bit 6");
        check(ClockLogic.days(127).equals(List.of(names)), "Monday through Sunday order");
        check(ClockLogic.calendarDays(0).isEmpty() && ClockLogic.daysMask(List.of()) == 0, "One-shot");
        for (Object days : new Object[]{"mon", JSONObject.NULL, List.of("monday"), List.of(" mon"), List.of(2), List.of("MON", "bad")})
            fails("INVALID_DAYS", () -> ClockLogic.daysMask(days));
        check(create("{\"hour\":7,\"minutes\":30,\"days\":[\"Sun\",\"Sat\",\"sun\"]}").daysMask() == 96, "JSON conversion");
        for (Object duration : new Object[]{0, -1, 86401, Long.MAX_VALUE, 1.5, "1", JSONObject.NULL})
            fails("INVALID_DURATION", () -> ClockLogic.timer(Map.of("durationSeconds", duration)));
        check(ClockLogic.timer(Map.of("durationSeconds", 1)).label().equals(""), "Minimum timer defaults");
        check(ClockLogic.timer(Map.of("durationSeconds", 86400L, "label", "Tea")).durationSeconds() == 86400, "Maximum timer");
        fails("INVALID_LABEL", () -> ClockLogic.timer(Map.of("durationSeconds", 60, "label", "\n")));
        for (Object value : new Object[]{0, -1, "1", 1.0, JSONObject.NULL}) fails("INVALID_ALARM_ID", () -> ClockLogic.alarmId(value));
        check(ClockLogic.alarmId(Long.MAX_VALUE) == Long.MAX_VALUE, "64-bit IDs");

        List<ClockLogic.Alarm> alarms = List.of(alarm(5, 8, 30, true, "Work"), alarm(3, 8, 30, true, "Work"),
                alarm(8, 8, 0, true, "Tea"), alarm(7, 7, 59, true, "Wake up"), alarm(1, 0, 0, false, "Night"));
        check(ClockLogic.search(alarms, false, "").stream().map(ClockLogic.Alarm::alarmId).toList().equals(List.of(7L, 8L, 3L, 5L, 1L)), "Enabled/time/minutes/ID order");
        check(ClockLogic.search(alarms, true, "night").isEmpty(), "Enabled filter");
        check(ClockLogic.search(alarms, false, " WORK ").size() == 2, "Label search");
        check(ClockLogic.search(alarms, false, "08:30").size() == 2, "Time search");
        long trigger = ClockLogic.triggerMs(2026, Calendar.FEBRUARY, 1, 7, 30, ZoneId.of("Asia/Shanghai"));
        check(trigger == Instant.parse("2026-01-31T23:30:00Z").toEpochMilli(), "Zero-based stored month and device zone");
        check(ClockLogic.iso(trigger).equals("2026-01-31T23:30:00Z"), "ISO timestamp");
        var scheduled = new ClockLogic.Alarm(12, defaults, true, List.of(new ClockLogic.Instance(trigger - 100, 6),
                new ClockLogic.Instance(trigger + 100, 0), new ClockLogic.Instance(trigger, 4)));
        check(scheduled.nextTriggerMs() == trigger, "Earliest active instance, missed excluded");
        for (int state : new int[]{-1, 6, 7, 8}) check(!new ClockLogic.Instance(trigger, state).active(), "Inactive state " + state);
        JSONObject item = ClockStore.item(scheduled);
        check(item.getBoolean("deleteAfterUse") && !item.getBoolean("repeating") && item.getLong("nextTriggerMs") == trigger, "Authoritative formatting");
        check(!ClockStore.item(alarms.get(0)).has("nextTriggerMs"), "No invented trigger");
        for (int uid : new int[]{0, 1000, 2000, 10042}) NativeAppAccess.enforceTrustedCaller(null, uid, "CLOCK_PERMISSION_DENIED");
        for (int uid : new int[]{-1, 10001, 11000}) fails("CLOCK_PERMISSION_DENIED", () -> NativeAppAccess.enforceTrustedCaller(null, uid, "CLOCK_PERMISSION_DENIED"));
        System.out.println("ClockLogicTest: " + checks + " checks passed");
    }
}

package org.agentos.assistant;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/** Exercise production scheduling orchestration, with an asynchronous DeskClock boundary. */
public final class ClockStoreTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static JSONObject call(Source source, String method, String json) throws Exception { return ClockStore.call(source, method, new JSONObject(json)); }

    private static final class Source implements ClockStore.Source {
        final Map<Long, ClockLogic.Alarm> alarms = new LinkedHashMap<>();
        final List<String> operations = new ArrayList<>();
        long lastId = 40, elapsed, due;
        ClockLogic.Settings pending;
        boolean duplicate, noInstances, ignoreUpdate, ignoreDelete, ignoreInstanceDelete, unavailable, denied, interrupted;
        ClockStore.NextAlarm next;
        ClockLogic.Timer timer;
        @Override public List<ClockLogic.Alarm> read(Long id) {
            if (denied) throw new SecurityException("sensitive label");
            if (pending != null && elapsed >= due) {
                ClockLogic.Settings settings = pending; pending = null;
                Long reuse = duplicate ? null : alarms.values().stream().filter(alarm ->
                        ClockLogic.update(alarm.settings(), Map.of("enabled", true)).equals(settings)).map(ClockLogic.Alarm::alarmId).findFirst().orElse(null);
                long saved = reuse == null ? ++lastId : reuse;
                alarms.put(saved, new ClockLogic.Alarm(saved, settings, false,
                        noInstances ? List.of() : List.of(new ClockLogic.Instance(1798196400000L, 0))));
            }
            return alarms.values().stream().filter(alarm -> id == null || alarm.alarmId() == id).toList();
        }
        @Override public long insert(ClockLogic.Settings settings) {
            operations.add("insert"); long id = ++lastId;
            alarms.put(id, new ClockLogic.Alarm(id, settings, false, List.of())); return id;
        }
        @Override public void update(long id, ClockLogic.Settings settings) {
            operations.add("update:" + id);
            if (!ignoreUpdate) alarms.put(id, new ClockLogic.Alarm(id, settings, false, alarms.get(id).instances()));
        }
        @Override public void remove(long id) { operations.add("remove:" + id); if (!ignoreDelete) alarms.remove(id); }
        @Override public void deleteInstances(long id) {
            operations.add("instances:" + id); var alarm = alarms.get(id);
            if (alarm != null && !ignoreInstanceDelete) alarms.put(id, new ClockLogic.Alarm(id, alarm.settings(), alarm.deleteAfterUse(), List.of()));
        }
        @Override public void sync() { operations.add("TIME_SET"); }
        @Override public void requireAlarmHandler() { if (unavailable) throw new IllegalStateException("CLOCK_APP_UNAVAILABLE"); }
        @Override public void schedule(ClockLogic.Settings settings) { operations.add("ACTION_SET_ALARM"); pending = settings; due = elapsed + 150; }
        @Override public void setTimer(ClockLogic.Timer timer) { this.timer = timer; operations.add("ACTION_SET_TIMER"); }
        @Override public void dismissTimer() { operations.add("ACTION_DISMISS_TIMER"); }
        @Override public ClockStore.NextAlarm nextAlarm() { return next; }
        @Override public ZoneId zone() { return ZoneId.of("Asia/Shanghai"); }
        @Override public long elapsedMs() { return elapsed; }
        @Override public void pause(long millis) throws InterruptedException { if (interrupted) throw new InterruptedException(); elapsed += millis; }
    }

    public static void main(String[] args) throws Exception {
        Source source = new Source();
        JSONObject disabled = call(source, "alarms/create", "{\"hour\":7,\"minutes\":30,\"enabled\":false,\"days\":[\"mon\",\"fri\"],\"label\":\"Work\"}");
        check(disabled.getLong("alarmId") == 41 && !disabled.getBoolean("enabled") && !disabled.has("nextTriggerMs"), "Disabled create readback");
        check(source.operations.equals(List.of("insert")), "Disabled creation never launches or schedules");
        source.operations.clear();
        JSONObject enabled = call(source, "alarms/toggle", "{\"alarmId\":41,\"enabled\":true}");
        check(enabled.getLong("alarmId") == 41 && enabled.has("nextTriggerMs") && source.elapsed == 150, "Waits for scheduling, reuses disabled row");
        check(source.operations.equals(List.of("ACTION_SET_ALARM")) && source.alarms.size() == 1, "Enable avoids duplicate and early delete");
        source.operations.clear();
        disabled = call(source, "alarms/toggle", "{\"alarmId\":41,\"enabled\":false}");
        check(!disabled.getBoolean("enabled") && !disabled.has("nextTriggerMs"), "Disable readback");
        check(source.operations.equals(List.of("update:41", "instances:41", "TIME_SET")), "Disable cancels instance and system schedule");
        source.duplicate = true; source.operations.clear();
        enabled = call(source, "alarms/toggle", "{\"alarmId\":41,\"enabled\":true}");
        check(enabled.getLong("alarmId") == 42 && enabled.getLong("previousAlarmId") == 41 && source.alarms.size() == 1, "Replacement ID and zero old disabled duplicates");
        check(source.operations.equals(List.of("ACTION_SET_ALARM", "remove:41", "instances:41", "TIME_SET")), "Duplicate removal only after successful schedule");
        source.operations.clear();
        JSONObject updated = call(source, "alarms/update", "{\"alarmId\":42,\"hour\":8,\"label\":\"Later\"}");
        check(updated.getLong("alarmId") == 43 && updated.getLong("previousAlarmId") == 42 && updated.getString("time").equals("08:30")
                && updated.getJSONArray("days").toString().equals("[\"mon\",\"fri\"]") && updated.has("nextTriggerIso"), "Enabled update merges fields and verifies replacement");
        check(source.operations.equals(List.of("remove:42", "instances:42", "TIME_SET", "ACTION_SET_ALARM")), "Old schedule cleared before new intent");
        source.operations.clear();
        call(source, "alarms/update", "{\"alarmId\":43,\"enabled\":false,\"minutes\":45,\"days\":[],\"vibrate\":false}");
        check(source.operations.equals(List.of("update:43", "instances:43", "TIME_SET")), "Final disabled update retains ID and clears schedules");
        updated = call(source, "alarms/get", "{\"alarmId\":43}");
        check(updated.getString("time").equals("08:45") && updated.getString("label").equals("Later") && !updated.getBoolean("repeating")
                && !updated.getBoolean("vibrate"), "Omitted fields preserved, explicit days clearing");
        source.operations.clear();
        for (String method : new String[]{"alarms/get", "alarms/delete", "alarms/update", "alarms/toggle"})
            fails("ALARM_NOT_FOUND", () -> call(source, method, "{\"alarmId\":999,\"enabled\":true}"));
        fails("INVALID_ARGUMENT", () -> call(source, "alarms/update", "{\"alarmId\":43}"));
        fails("INVALID_ARGUMENT", () -> call(source, "alarms/toggle", "{\"alarmId\":43}"));
        fails("INVALID_HOUR", () -> call(source, "alarms/update", "{\"alarmId\":43,\"hour\":25}"));
        check(source.operations.isEmpty(), "Rejected writes do not mutate");
        source.unavailable = true;
        fails("CLOCK_APP_UNAVAILABLE", () -> call(source, "alarms/update", "{\"alarmId\":43,\"enabled\":true}"));
        check(source.alarms.containsKey(43L) && source.operations.isEmpty(), "Missing handler checked before deleting old alarm");
        source.unavailable = false;
        JSONObject deleted = call(source, "alarms/delete", "{\"alarmId\":43}");
        check(deleted.getBoolean("deleted") && deleted.getString("time").equals("08:45") && deleted.getString("label").equals("Later") && source.alarms.isEmpty(), "Verified deletion identity");
        check(source.operations.equals(List.of("remove:43", "instances:43", "TIME_SET")), "Delete synchronizes scheduling");

        Source failures = new Source(); failures.noInstances = true;
        fails("ALARM_CREATE_NOT_VERIFIED", () -> call(failures, "alarms/create", "{\"hour\":7,\"minutes\":0}"));
        check(failures.elapsed == 3000 && failures.alarms.get(41L).settings().enabled(), "Enabled template alone is not successful scheduling; bounded 3s");
        failures.ignoreUpdate = true;
        fails("ALARM_UPDATE_NOT_VERIFIED", () -> call(failures, "alarms/toggle", "{\"alarmId\":41,\"enabled\":false}"));
        failures.ignoreUpdate = false; failures.ignoreInstanceDelete = true;
        failures.alarms.put(41L, new ClockLogic.Alarm(41, failures.alarms.get(41L).settings(), false, List.of(new ClockLogic.Instance(123, 0))));
        fails("ALARM_UPDATE_NOT_VERIFIED", () -> call(failures, "alarms/toggle", "{\"alarmId\":41,\"enabled\":false}"));
        failures.ignoreDelete = true;
        fails("ALARM_DELETE_NOT_VERIFIED", () -> call(failures, "alarms/delete", "{\"alarmId\":41}"));
        failures.denied = true;
        fails("CLOCK_PERMISSION_DENIED", () -> call(failures, "alarms/list", "{}"));
        Source interrupted = new Source(); interrupted.interrupted = true;
        fails("CLOCK_OPERATION_INTERRUPTED", () -> call(interrupted, "alarms/create", "{\"hour\":7,\"minutes\":0}"));
        check(Thread.interrupted(), "Interrupted verification restores interrupt flag");

        Source reads = new Source();
        call(reads, "alarms/create", "{\"hour\":9,\"minutes\":0,\"label\":\"Tea\"}");
        call(reads, "alarms/create", "{\"hour\":7,\"minutes\":0,\"enabled\":false,\"label\":\"Work\"}");
        JSONObject listed = call(reads, "alarms/list", "{}");
        check(listed.getInt("total") == 2 && listed.getInt("enabledCount") == 1 && listed.getJSONArray("items").getJSONObject(0).getString("label").equals("Tea"), "List count and order");
        check(listed.isNull("nextAlarm") && listed.getString("timezone").equals("Asia/Shanghai"), "Next alarm uses service, never inferred from template");
        check(call(reads, "alarms/list", "{\"query\":\"work\"}").getInt("enabledCount") == 0, "Filtered counts");
        check(call(reads, "alarms/list", "{\"enabledOnly\":true}").getInt("total") == 1, "Enabled-only list");
        reads.next = new ClockStore.NextAlarm(1798196400000L, "com.android.deskclock");
        check(call(reads, "alarms/next", "{}").getJSONObject("nextAlarm").getJSONObject("alarm").getLong("alarmId") == 41, "Next includes matching DeskClock metadata");
        reads.next = new ClockStore.NextAlarm(1798196400000L, "other.clock");
        check(!call(reads, "alarms/next", "{}").getJSONObject("nextAlarm").has("alarm"), "Other package's alarm not misattributed");
        fails("INVALID_ARGUMENT", () -> call(reads, "alarms/list", "{\"enabledOnly\":1}"));
        fails("INVALID_QUERY", () -> call(reads, "alarms/list", "{\"query\":null}"));
        reads.operations.clear();
        JSONObject timer = call(reads, "timer/set", "{\"durationSeconds\":90,\"label\":\"Tea\"}");
        check(timer.getBoolean("started") && reads.timer.equals(new ClockLogic.Timer(90, "Tea")), "Timer fields forwarded");
        JSONObject dismiss = call(reads, "timer/dismiss", "{}");
        check(dismiss.getBoolean("requested") && !dismiss.has("dismissed") && reads.operations.equals(List.of("ACTION_SET_TIMER", "ACTION_DISMISS_TIMER")), "Honest timer request semantics");
        fails("INVALID_DURATION", () -> call(reads, "timer/set", "{\"durationSeconds\":86401}"));
        fails("CLOCK_ACTION_UNSUPPORTED", () -> call(reads, "timer/list", "{}"));
        System.out.println("ClockStoreTest: " + checks + " checks passed (DeskClock boundary double; no device actions)");
    }
}

package org.agentos.assistant;

import android.app.AlarmManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.RingtoneManager;
import android.net.Uri;
import android.provider.AlarmClock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.json.JSONArray;
import org.json.JSONObject;

/** DeskClock owns both the GUI data and AlarmManager scheduling. No shadow alarm database. */
final class ClockStore {
    private static final String PACKAGE = "com.android.deskclock";
    private static final long VERIFY_MS = 3000;
    record NextAlarm(long triggerMs, String packageName) {}

    /** Narrow on-device boundary so asynchronous scheduling and verification are host-testable. */
    interface Source {
        List<ClockLogic.Alarm> read(Long id);
        long insert(ClockLogic.Settings settings);
        void update(long id, ClockLogic.Settings settings);
        void remove(long id);
        void deleteInstances(long id);
        void sync();
        void requireAlarmHandler();
        void schedule(ClockLogic.Settings settings);
        void setTimer(ClockLogic.Timer timer);
        void dismissTimer();
        NextAlarm nextAlarm();
        ZoneId zone();
        default long elapsedMs() { return System.nanoTime() / 1_000_000; }
        default void pause(long millis) throws InterruptedException { Thread.sleep(millis); }
    }

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        return call(new Device(context), method, input);
    }

    // Serialize our own read/modify/schedule sequences, including the bounded asynchronous readback.
    static synchronized JSONObject call(Source source, String method, JSONObject input) throws Exception {
        try {
            return switch (method == null ? "" : method) {
                case "alarms/list" -> list(source, input);
                case "alarms/get" -> item(get(source, ClockLogic.alarmId(input.opt("alarmId"))));
                case "alarms/next" -> next(source, source.read(null));
                case "alarms/create" -> create(source, ClockLogic.create(values(input)));
                case "alarms/update" -> update(source, input, false);
                case "alarms/toggle" -> update(source, input, true);
                case "alarms/delete" -> delete(source, ClockLogic.alarmId(input.opt("alarmId")));
                case "timer/set" -> {
                    ClockLogic.Timer timer = ClockLogic.timer(values(input)); source.setTimer(timer);
                    yield new JSONObject().put("started", true).put("durationSeconds", timer.durationSeconds())
                            .put("label", timer.label()).put("action", "ACTION_SET_TIMER");
                }
                case "timer/dismiss" -> {
                    source.dismissTimer(); yield new JSONObject().put("requested", true).put("action", "ACTION_DISMISS_TIMER");
                }
                default -> throw new IllegalArgumentException("CLOCK_ACTION_UNSUPPORTED");
            };
        } catch (SecurityException denied) { throw new SecurityException("CLOCK_PERMISSION_DENIED"); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new IllegalStateException("CLOCK_OPERATION_INTERRUPTED");
        }
    }

    private static JSONObject list(Source source, JSONObject input) throws Exception {
        boolean enabledOnly = input.has("enabledOnly") && ClockLogic.flag(input.opt("enabledOnly"));
        String query = input.has("query") ? ClockLogic.text(input.opt("query"), 256, "INVALID_QUERY") : "";
        List<ClockLogic.Alarm> all = source.read(null), matched = ClockLogic.search(all, enabledOnly, query);
        JSONArray items = new JSONArray();
        for (ClockLogic.Alarm alarm : matched) items.put(item(alarm));
        return next(source, all).put("items", items).put("total", matched.size())
                .put("enabledCount", matched.stream().filter(alarm -> alarm.settings().enabled()).count());
    }

    private static JSONObject next(Source source, List<ClockLogic.Alarm> alarms) throws Exception {
        NextAlarm next = source.nextAlarm();
        JSONObject result = new JSONObject().put("timezone", source.zone().getId()).put("nextAlarm", JSONObject.NULL);
        if (next != null) {
            JSONObject value = new JSONObject().put("triggerMs", next.triggerMs()).put("triggerIso", ClockLogic.iso(next.triggerMs()))
                    .put("packageName", next.packageName() == null ? JSONObject.NULL : next.packageName());
            if (PACKAGE.equals(next.packageName())) for (ClockLogic.Alarm alarm : alarms.stream().sorted(ClockLogic.ORDER).toList()) {
                if (alarm.settings().enabled() && Long.valueOf(next.triggerMs()).equals(alarm.nextTriggerMs())) {
                    value.put("alarm", item(alarm)); break;
                }
            }
            result.put("nextAlarm", value);
        }
        return result;
    }

    private static ClockLogic.Alarm find(Source source, long id) {
        List<ClockLogic.Alarm> alarms = source.read(id);
        return alarms.isEmpty() ? null : alarms.get(0);
    }

    private static ClockLogic.Alarm get(Source source, long id) {
        ClockLogic.Alarm alarm = find(source, id);
        if (alarm == null) throw new IllegalArgumentException("ALARM_NOT_FOUND");
        return alarm;
    }

    private static JSONObject create(Source source, ClockLogic.Settings settings) throws Exception {
        if (settings.enabled()) {
            source.requireAlarmHandler();
            return item(schedule(source, settings, null, "ALARM_CREATE_NOT_VERIFIED"));
        }
        long id = source.insert(settings);
        if (id <= 0) throw new IllegalStateException("ALARM_CREATE_NOT_VERIFIED");
        return item(verify(source, id, settings, "ALARM_CREATE_NOT_VERIFIED"));
    }

    private static JSONObject update(Source source, JSONObject input, boolean toggle) throws Exception {
        long id = ClockLogic.alarmId(input.opt("alarmId"));
        ClockLogic.Alarm old = get(source, id);
        Map<String, Object> patch = toggle ? Map.of("enabled", ClockLogic.flag(input.opt("enabled"))) : values(input);
        ClockLogic.Settings settings = ClockLogic.update(old.settings(), patch);
        if (!settings.enabled()) {
            source.update(id, settings); source.deleteInstances(id); source.sync();
            return item(verify(source, id, settings, "ALARM_UPDATE_NOT_VERIFIED"));
        }
        source.requireAlarmHandler();
        ClockLogic.Alarm saved;
        if (toggle) {
            // ACTION_SET_ALARM usually reuses the matching row. Do not lose a disabled alarm first.
            saved = schedule(source, settings, id, "ALARM_UPDATE_NOT_VERIFIED");
            if (saved.alarmId() != id) {
                ClockLogic.Alarm remaining = find(source, id);
                if (remaining != null) {
                    if (remaining.settings().enabled() || !remaining.settings().equals(old.settings()))
                        throw new IllegalStateException("ALARM_CHANGED_RETRY");
                    remove(source, id);
                }
                saved = verify(source, saved.alarmId(), settings, "ALARM_UPDATE_NOT_VERIFIED");
            }
        } else {
            // TIME_SET alone cannot recreate instances after a direct edit of an enabled template.
            remove(source, id);
            saved = schedule(source, settings, null, "ALARM_UPDATE_NOT_VERIFIED");
        }
        JSONObject result = item(saved);
        if (saved.alarmId() != id) result.put("previousAlarmId", id);
        return result;
    }

    private static ClockLogic.Alarm schedule(Source source, ClockLogic.Settings settings, Long preferredId, String code) throws Exception {
        Set<Long> before = source.read(null).stream().map(ClockLogic.Alarm::alarmId).collect(Collectors.toSet());
        source.schedule(settings);
        long deadline = source.elapsedMs() + VERIFY_MS;
        do {
            List<ClockLogic.Alarm> matches = source.read(null).stream().filter(alarm -> verified(alarm, settings)).sorted(
                    java.util.Comparator.comparingInt((ClockLogic.Alarm alarm) -> preferredId != null && alarm.alarmId() == preferredId ? 0
                            : !before.contains(alarm.alarmId()) ? 1 : 2).thenComparingLong(ClockLogic.Alarm::alarmId)).toList();
            if (!matches.isEmpty()) return matches.get(0);
        } while (pause(source, deadline));
        throw new IllegalStateException(code);
    }

    private static ClockLogic.Alarm verify(Source source, long id, ClockLogic.Settings settings, String code) throws Exception {
        long deadline = source.elapsedMs() + VERIFY_MS;
        do {
            ClockLogic.Alarm alarm = find(source, id);
            if (alarm != null && verified(alarm, settings)) return alarm;
        } while (pause(source, deadline));
        throw new IllegalStateException(code);
    }

    private static boolean verified(ClockLogic.Alarm alarm, ClockLogic.Settings settings) {
        return alarm.settings().equals(settings) && (settings.enabled() ? alarm.nextTriggerMs() != null : alarm.instances().isEmpty());
    }

    private static boolean pause(Source source, long deadline) throws InterruptedException {
        long remaining = deadline - source.elapsedMs();
        if (remaining <= 0) return false;
        source.pause(Math.min(75, remaining)); return true;
    }

    private static void remove(Source source, long id) throws Exception {
        source.remove(id); source.deleteInstances(id); source.sync();
        long deadline = source.elapsedMs() + VERIFY_MS;
        do { if (find(source, id) == null) return; } while (pause(source, deadline));
        throw new IllegalStateException("ALARM_DELETE_NOT_VERIFIED");
    }

    private static JSONObject delete(Source source, long id) throws Exception {
        ClockLogic.Alarm old = get(source, id); remove(source, id);
        return new JSONObject().put("deleted", true).put("alarmId", id)
                .put("time", ClockLogic.timeFormatted(old.settings())).put("label", old.settings().label());
    }

    static JSONObject item(ClockLogic.Alarm alarm) throws Exception {
        ClockLogic.Settings settings = alarm.settings();
        JSONObject result = new JSONObject().put("alarmId", alarm.alarmId()).put("hour", settings.hour()).put("minutes", settings.minutes())
                .put("time", ClockLogic.timeFormatted(settings)).put("enabled", settings.enabled()).put("days", new JSONArray(ClockLogic.days(settings.daysMask())))
                .put("repeating", settings.daysMask() != 0).put("vibrate", settings.vibrate()).put("label", settings.label()).put("deleteAfterUse", alarm.deleteAfterUse());
        Long next = alarm.nextTriggerMs();
        if (next != null) result.put("nextTriggerMs", next).put("nextTriggerIso", ClockLogic.iso(next));
        return result;
    }

    static Map<String, Object> values(JSONObject input) throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        var keys = input.keys();
        while (keys.hasNext()) {
            String key = keys.next(); Object value = input.get(key);
            if (value instanceof JSONArray array) {
                List<Object> list = new ArrayList<>(); for (int i = 0; i < array.length(); i++) list.add(array.get(i)); value = list;
            }
            result.put(key, value);
        }
        return result;
    }

    private static final class Device implements Source {
        private static final Uri ALARMS = Uri.parse("content://com.android.deskclock/alarms");
        private static final Uri INSTANCES = Uri.parse("content://com.android.deskclock/instances");
        private final Context context;
        private final ContentResolver resolver;
        private final ZoneId zone = ZoneId.systemDefault();
        Device(Context context) { this.context = context; resolver = context.getContentResolver(); }
        @Override public ZoneId zone() { return zone; }

        @Override public List<ClockLogic.Alarm> read(Long id) {
            Map<Long, List<ClockLogic.Instance>> instances = new HashMap<>();
            String[] args = id == null ? null : new String[]{id.toString()};
            try (Cursor cursor = resolver.query(INSTANCES, new String[]{"alarm_id", "year", "month", "day", "hour", "minutes", "alarm_state"},
                    id == null ? null : "alarm_id=?", args, null)) {
                requireCursor(cursor);
                while (cursor.moveToNext()) instances.computeIfAbsent(cursor.getLong(0), ignored -> new ArrayList<>()).add(new ClockLogic.Instance(
                        ClockLogic.triggerMs(cursor.getInt(1), cursor.getInt(2), cursor.getInt(3), cursor.getInt(4), cursor.getInt(5), zone), cursor.getInt(6)));
            }
            List<ClockLogic.Alarm> alarms = new ArrayList<>();
            try (Cursor cursor = resolver.query(ALARMS, new String[]{"_id", "hour", "minutes", "daysofweek", "enabled", "vibrate", "label", "delete_after_use"},
                    id == null ? null : "_id=?", args, null)) {
                requireCursor(cursor);
                while (cursor.moveToNext()) alarms.add(new ClockLogic.Alarm(cursor.getLong(0), new ClockLogic.Settings(cursor.getInt(1), cursor.getInt(2),
                        cursor.isNull(6) ? "" : cursor.getString(6), cursor.getInt(3), cursor.getInt(5) != 0, cursor.getInt(4) != 0), cursor.getInt(7) != 0,
                        instances.getOrDefault(cursor.getLong(0), List.of())));
            }
            return alarms;
        }

        private static ContentValues fields(ClockLogic.Settings settings) {
            ContentValues values = new ContentValues();
            values.put("hour", settings.hour()); values.put("minutes", settings.minutes()); values.put("daysofweek", settings.daysMask());
            values.put("enabled", settings.enabled() ? 1 : 0); values.put("vibrate", settings.vibrate() ? 1 : 0); values.put("label", settings.label());
            return values;
        }
        @Override public long insert(ClockLogic.Settings settings) {
            ContentValues values = fields(settings); values.put("delete_after_use", 0); values.put("incvol", 0);
            values.put("ringtone", RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM).toString());
            Uri saved = resolver.insert(ALARMS, values); return saved == null ? -1 : ContentUris.parseId(saved);
        }
        @Override public void update(long id, ClockLogic.Settings settings) { resolver.update(ContentUris.withAppendedId(ALARMS, id), fields(settings), null, null); }
        @Override public void remove(long id) { resolver.delete(ContentUris.withAppendedId(ALARMS, id), null, null); }
        @Override public void deleteInstances(long id) { resolver.delete(INSTANCES, "alarm_id=?", new String[]{Long.toString(id)}); }
        @Override public void sync() {
            context.sendBroadcast(new Intent(Intent.ACTION_TIME_CHANGED).setComponent(new ComponentName(PACKAGE, PACKAGE + ".AlarmInitReceiver")));
        }
        private static Intent intent(String action) { return new Intent(action).setPackage(PACKAGE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); }
        private void requireHandler(Intent intent) {
            if (intent.resolveActivity(context.getPackageManager()) == null) throw new IllegalStateException("CLOCK_APP_UNAVAILABLE");
        }
        @Override public void requireAlarmHandler() { requireHandler(intent(AlarmClock.ACTION_SET_ALARM)); }
        private void launch(Intent intent) {
            requireHandler(intent);
            try { context.startActivity(intent); }
            catch (ActivityNotFoundException unavailable) { throw new IllegalStateException("CLOCK_APP_UNAVAILABLE"); }
        }
        @Override public void schedule(ClockLogic.Settings settings) {
            launch(intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, settings.hour()).putExtra(AlarmClock.EXTRA_MINUTES, settings.minutes())
                    .putExtra(AlarmClock.EXTRA_MESSAGE, settings.label()).putExtra(AlarmClock.EXTRA_VIBRATE, settings.vibrate())
                    .putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ClockLogic.calendarDays(settings.daysMask())).putExtra(AlarmClock.EXTRA_SKIP_UI, true));
        }
        @Override public void setTimer(ClockLogic.Timer timer) {
            launch(intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, timer.durationSeconds())
                    .putExtra(AlarmClock.EXTRA_MESSAGE, timer.label()).putExtra(AlarmClock.EXTRA_SKIP_UI, true));
        }
        @Override public void dismissTimer() { launch(intent(AlarmClock.ACTION_DISMISS_TIMER)); }
        @Override public NextAlarm nextAlarm() {
            AlarmManager manager = context.getSystemService(AlarmManager.class);
            if (manager == null) throw new IllegalStateException("CLOCK_SERVICE_UNAVAILABLE");
            AlarmManager.AlarmClockInfo next = manager.getNextAlarmClock();
            return next == null ? null : new NextAlarm(next.getTriggerTime(), next.getShowIntent() == null ? null : next.getShowIntent().getCreatorPackage());
        }
        private static void requireCursor(Cursor cursor) { if (cursor == null) throw new IllegalStateException("CLOCK_SOURCE_UNAVAILABLE"); }
    }

    private ClockStore() {}
}

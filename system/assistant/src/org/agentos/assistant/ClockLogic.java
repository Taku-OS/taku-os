package org.agentos.assistant;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Comparator;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** DeskClock alarm semantics and validation, independent of Android and JSON. */
final class ClockLogic {
    static final List<String> FIELDS = List.of("hour", "minutes", "label", "days", "vibrate", "enabled");
    private static final List<String> DAYS = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun");
    private static final int[] CALENDAR_DAYS = {Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
            Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY};
    static final Comparator<Alarm> ORDER = Comparator.comparing((Alarm alarm) -> alarm.settings().enabled()).reversed()
            .thenComparingInt(alarm -> alarm.settings().hour()).thenComparingInt(alarm -> alarm.settings().minutes())
            .thenComparingLong(Alarm::alarmId);

    record Settings(int hour, int minutes, String label, int daysMask, boolean vibrate, boolean enabled) {}
    record Instance(long triggerMs, int state) {
        // DeskClock states 0..5 are silent/low/hidden/high notification, snoozed and fired.
        // Missed (6), predismissed (7) and dismissed (8) no longer represent a pending alarm.
        boolean active() { return state >= 0 && state <= 5; }
    }
    record Alarm(long alarmId, Settings settings, boolean deleteAfterUse, List<Instance> instances) {
        Alarm { instances = List.copyOf(instances); }
        Long nextTriggerMs() {
            return instances.stream().filter(Instance::active).map(Instance::triggerMs).min(Long::compareTo).orElse(null);
        }
    }
    record Timer(int durationSeconds, String label) {}

    static Settings create(Map<String, ?> input) {
        return merge(new Settings(0, 0, "", 0, true, true), input, true);
    }

    static Settings update(Settings current, Map<String, ?> input) {
        if (FIELDS.stream().noneMatch(input::containsKey)) throw new IllegalArgumentException("INVALID_ARGUMENT");
        return merge(current, input, false);
    }

    private static Settings merge(Settings current, Map<String, ?> input, boolean create) {
        return new Settings(create || input.containsKey("hour") ? number(input.get("hour"), 0, 23, "INVALID_HOUR") : current.hour(),
                create || input.containsKey("minutes") ? number(input.get("minutes"), 0, 59, "INVALID_MINUTES") : current.minutes(),
                input.containsKey("label") ? text(input.get("label"), 200, "INVALID_LABEL") : current.label(),
                input.containsKey("days") ? daysMask(input.get("days")) : current.daysMask(),
                input.containsKey("vibrate") ? flag(input.get("vibrate")) : current.vibrate(),
                input.containsKey("enabled") ? flag(input.get("enabled")) : current.enabled());
    }

    static Timer timer(Map<String, ?> input) {
        return new Timer(number(input.get("durationSeconds"), 1, 86400, "INVALID_DURATION"),
                input.containsKey("label") ? text(input.get("label"), 200, "INVALID_LABEL") : "");
    }

    static long alarmId(Object value) {
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() <= 0)
            throw new IllegalArgumentException("INVALID_ALARM_ID");
        return ((Number) value).longValue();
    }

    static boolean flag(Object value) {
        if (!(value instanceof Boolean flag)) throw new IllegalArgumentException("INVALID_ARGUMENT");
        return flag;
    }

    private static int number(Object value, int min, int max, String code) {
        if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException(code);
        long number = ((Number) value).longValue();
        if (number < min || number > max) throw new IllegalArgumentException(code);
        return (int) number;
    }

    static String text(Object value, int max, String code) {
        if (!(value instanceof String text) || text.length() > max || text.codePoints().anyMatch(c ->
                Character.isISOControl(c) || Character.getType(c) == Character.FORMAT))
            throw new IllegalArgumentException(code);
        return text;
    }

    static int daysMask(Object value) {
        if (!(value instanceof List<?> days)) throw new IllegalArgumentException("INVALID_DAYS");
        int mask = 0;
        for (Object day : days) {
            if (!(day instanceof String name)) throw new IllegalArgumentException("INVALID_DAYS");
            int index = DAYS.indexOf(name.toLowerCase(Locale.ROOT));
            if (index < 0) throw new IllegalArgumentException("INVALID_DAYS");
            mask |= 1 << index;
        }
        return mask;
    }

    static List<String> days(int mask) {
        List<String> days = new ArrayList<>();
        for (int i = 0; i < DAYS.size(); i++) if ((mask & (1 << i)) != 0) days.add(DAYS.get(i));
        return List.copyOf(days);
    }

    static ArrayList<Integer> calendarDays(int mask) {
        ArrayList<Integer> days = new ArrayList<>();
        for (int i = 0; i < CALENDAR_DAYS.length; i++) if ((mask & (1 << i)) != 0) days.add(CALENDAR_DAYS[i]);
        return days;
    }

    static String timeFormatted(Settings settings) { return String.format(Locale.ROOT, "%02d:%02d", settings.hour(), settings.minutes()); }
    static String iso(long millis) { return Instant.ofEpochMilli(millis).toString(); }

    /** DeskClock stores Calendar.MONTH (zero-based), and resolves DST with Calendar too. */
    static long triggerMs(int year, int month, int day, int hour, int minutes, ZoneId zone) {
        Calendar calendar = new GregorianCalendar(TimeZone.getTimeZone(zone));
        calendar.clear(); calendar.set(year, month, day, hour, minutes, 0);
        return calendar.getTimeInMillis();
    }

    static List<Alarm> search(List<Alarm> alarms, boolean enabledOnly, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        return alarms.stream().filter(alarm -> !enabledOnly || alarm.settings().enabled())
                .filter(alarm -> alarm.settings().label().toLowerCase(Locale.ROOT).contains(needle)
                        || timeFormatted(alarm.settings()).contains(needle)).sorted(ORDER).toList();
    }

    private ClockLogic() {}
}

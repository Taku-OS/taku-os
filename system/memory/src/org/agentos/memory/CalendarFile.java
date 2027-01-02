package org.agentos.memory;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/** Reads timed, one-off events from an .ics file. Anything it cannot place exactly is counted as skipped, never guessed. */
final class CalendarFile {
    private static final int MAX_LENGTH = 262_144;
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss").withResolverStyle(ResolverStyle.STRICT);

    record Result(List<JSONObject> events, int skipped) {}

    private CalendarFile() {}

    static Result read(String file, ZoneId device) {
        if (file.length() > MAX_LENGTH) throw new IllegalArgumentException("CALENDAR_FILE_TOO_LARGE");
        List<JSONObject> events = new ArrayList<>();
        int skipped = 0, nested = 0;
        Map<String, String[]> event = null;
        // A line starting with a space or tab continues the one before it.
        for (String line : file.replaceAll("\r?\n[ \t]", "").split("\r?\n")) {
            int colon = valueStart(line);
            if (colon < 0) continue;
            String[] name = line.substring(0, colon).split(";", 2);
            String key = name[0].toUpperCase(java.util.Locale.ROOT), value = line.substring(colon + 1);
            if (key.equals("BEGIN") && value.equalsIgnoreCase("VEVENT")) event = new HashMap<>();
            else if (event == null) continue;
            else if (key.equals("BEGIN")) nested++;
            else if (key.equals("END") && nested > 0) nested--;
            else if (key.equals("END")) {
                JSONObject read = event(event, device);
                if (read == null) skipped++; else events.add(read);
                event = null;
            } else if (nested == 0) event.put(key, new String[]{name.length > 1 ? name[1] : "", value});
        }
        return new Result(events, skipped);
    }

    private static int valueStart(String line) {
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            if (line.charAt(i) == '"') quoted = !quoted;
            else if (line.charAt(i) == ':' && !quoted) return i;
        }
        return -1;
    }

    private static JSONObject event(Map<String, String[]> event, ZoneId device) {
        String[] title = event.get("SUMMARY"), start = event.get("DTSTART"), end = event.get("DTEND"), length = event.get("DURATION");
        String[] status = event.get("STATUS");
        // RECURRENCE-ID marks one moved instance of a series, which is skipped like the series itself.
        if (title == null || start == null || event.containsKey("RRULE") || event.containsKey("RDATE") || event.containsKey("RECURRENCE-ID")
                || status != null && status[1].equalsIgnoreCase("CANCELLED")) return null;
        try {
            ZoneId zone = zone(start, device);
            LocalDateTime from = time(start, zone);
            LocalDateTime to = end != null ? LocalDateTime.ofInstant(time(end, zone(end, device)).atZone(zone(end, device)).toInstant(), zone)
                    : from.atZone(zone).plus(Duration.parse(length[1])).toLocalDateTime();
            return new JSONObject().put("title", unescape(title[1])).put("start", from.toString()).put("end", to.toString()).put("zone", zone.getId());
        } catch (java.time.DateTimeException | NullPointerException | org.json.JSONException unreadable) {
            return null;
        }
    }

    private static ZoneId zone(String[] value, ZoneId device) {
        if (value[1].endsWith("Z")) return device;
        for (String parameter : value[0].split(";"))
            if (parameter.regionMatches(true, 0, "TZID=", 0, 5)) return ZoneId.of(parameter.substring(5).replace("\"", ""));
        return device;
    }

    /** All-day events have no hours to compare, so they fail to parse here and are skipped. */
    private static LocalDateTime time(String[] value, ZoneId zone) {
        boolean utc = value[1].endsWith("Z");
        LocalDateTime time = LocalDateTime.parse(utc ? value[1].substring(0, value[1].length() - 1) : value[1], LOCAL);
        return utc ? LocalDateTime.ofInstant(time.toInstant(ZoneOffset.UTC), zone) : time;
    }

    private static String unescape(String text) {
        return text.replaceAll("\\\\[nN]", " ").replaceAll("\\\\([,;\\\\])", "$1").strip();
    }
}

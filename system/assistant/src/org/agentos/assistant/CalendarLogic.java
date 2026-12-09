package org.agentos.assistant;

import java.net.URI;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.*;

/** Calendar semantics independent of Android. Intervals are half-open [start,end). */
final class CalendarLogic {
    record Busy(long eventId, long start, long end, boolean allDay, boolean declined, boolean available, String title) {}
    record Slot(long start, long end) {}
    record MeetingLink(String provider, String url) {}
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\\\"']+", Pattern.CASE_INSENSITIVE);
    static List<MeetingLink> links(String... sources) {
        Map<String, MeetingLink> links = new LinkedHashMap<>();
        for (String source : sources) {
            if (source == null) continue;
            Matcher matcher = URL.matcher(source);
            while (matcher.find() && links.size() < 10) {
                String url = matcher.group().replace("&amp;", "&").replaceAll("[.,;!?)\\]}]+$", "");
                if (url.length() > 2048) continue;
                try {
                    URI uri = URI.create(url);
                    String host = uri.getHost();
                    if (host == null || uri.getUserInfo() != null) continue;
                    host = host.toLowerCase(Locale.ROOT);
                    String provider = host.equals("meet.google.com") ? "google_meet"
                            : domain(host, "zoom.us") || domain(host, "zoom.com") ? "zoom"
                            : host.equals("teams.microsoft.com") || host.equals("teams.live.com") ? "teams"
                            : domain(host, "webex.com") ? "webex"
                            : domain(host, "gotomeeting.com") || domain(host, "goto.com") ? "goto"
                            : host.equals("meet.jit.si") ? "jitsi" : null;
                    if (provider != null && uri.getRawPath() != null && uri.getRawPath().length() > 1)
                        links.putIfAbsent(url, new MeetingLink(provider, url));
                } catch (IllegalArgumentException ignored) {}
            }
        }
        return List.copyOf(links.values());
    }
    private static boolean domain(String host, String root) { return host.equals(root) || host.endsWith("." + root); }
    static void range(long start, long end) {
        if (start <= 0 || end <= start || end > 253402300799999L) throw new IllegalArgumentException("CALENDAR_RANGE_INVALID");
    }
    static void window(long start, long end) {
        range(start, end);
        if (end - start > 366L * 86400000) throw new IllegalArgumentException("CALENDAR_WINDOW_TOO_LARGE");
    }
    static String text(String value, int max, boolean required) {
        if (value == null || value.length() > max || (required && value.isBlank()) || value.indexOf('\0') >= 0)
            throw new IllegalArgumentException("CALENDAR_TEXT_INVALID");
        return value;
    }
    static void event(String title, long start, long end, String zone, boolean allDay) {
        text(title, 500, true); range(start, end);
        timezone(zone);
        allDay(start, end, zone, allDay);
    }
    static void timezone(String zone) {
        if (!ZoneId.getAvailableZoneIds().contains(zone)) throw new IllegalArgumentException("CALENDAR_TIMEZONE_INVALID");
    }
    static void allDay(long start, long end, String zone, boolean allDay) {
        if (allDay && (!"UTC".equals(zone) || start % 86400000 != 0 || end % 86400000 != 0))
            throw new IllegalArgumentException("CALENDAR_ALL_DAY_REQUIRES_UTC_MIDNIGHT");
    }
    static boolean busy(Busy event, boolean includeAllDay) {
        return !event.declined && !event.available && (includeAllDay || !event.allDay) && event.end > event.start;
    }
    static boolean overlaps(long a, long b, long c, long d) { return a < d && c < b; }
    static List<Busy> conflicts(List<Busy> events, long start, long end, long excludeId, boolean includeAllDay) {
        window(start, end);
        return events.stream().filter(e -> e.eventId != excludeId && busy(e, includeAllDay) && overlaps(start,end,e.start,e.end)).toList();
    }
    /** Returns maximal free intervals of at least durationMinutes, not an unbounded list of start times. */
    static List<Slot> free(List<Busy> events, long start, long end, int durationMinutes, boolean includeAllDay) {
        window(start,end);
        if (durationMinutes < 1 || durationMinutes > 527040) throw new IllegalArgumentException("CALENDAR_DURATION_INVALID");
        long duration = durationMinutes * 60000L, cursor = start;
        List<Busy> sorted = new ArrayList<>(conflicts(events,start,end,-1,includeAllDay));
        sorted.sort(Comparator.comparingLong(Busy::start));
        List<Slot> result = new ArrayList<>();
        for (Busy e : sorted) {
            long begin = Math.max(start,e.start), finish = Math.min(end,e.end);
            if (begin - cursor >= duration) result.add(new Slot(cursor,begin));
            cursor = Math.max(cursor,finish);
        }
        if (end - cursor >= duration) result.add(new Slot(cursor,end));
        return result;
    }
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,63}$");
    static String email(String value) {
        if (value == null || value.length() > 320 || value.indexOf('\0') >= 0)
            throw new IllegalArgumentException("CALENDAR_EMAIL_INVALID");
        String clean = value.trim().toLowerCase(Locale.ROOT);
        if (!EMAIL.matcher(clean).matches() || clean.contains(".."))
            throw new IllegalArgumentException("CALENDAR_EMAIL_INVALID");
        return clean;
    }
    static String rsvpResponse(String value) {
        if (value == null) throw new IllegalArgumentException("CALENDAR_RSVP_INVALID");
        String clean = value.trim().toLowerCase(Locale.ROOT);
        if (!clean.equals("accepted") && !clean.equals("declined") && !clean.equals("tentative"))
            throw new IllegalArgumentException("CALENDAR_RSVP_INVALID");
        return clean;
    }
    private CalendarLogic() {}
}

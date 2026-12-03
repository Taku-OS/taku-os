// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.database.Cursor;
import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Instances;
import java.lang.reflect.Proxy;
import java.util.List;

public final class MeetingLookCalendarTest {
    private static final long MINUTE = 60_000L;
    private static final long NOW = 2_000_000_000_000L;
    private static final String INVITE = "https://us02web.zoom.us/j/123456789?pwd=demo%3D";
    private static final String OTHER_INVITE = "https://zoom.us/j/987654321";
    private static final List<String> COLUMNS = List.of(Instances.BEGIN, Instances.END, Instances.ALL_DAY,
            Instances.STATUS, Instances.SELF_ATTENDEE_STATUS, Instances.TITLE,
            Instances.EVENT_LOCATION, Instances.DESCRIPTION);

    private static Object[] event(int begin, int end, String title, String location, String description) {
        return new Object[]{NOW + MINUTE * begin, NOW + MINUTE * end, 0, Events.STATUS_CONFIRMED,
                Attendees.ATTENDEE_STATUS_ACCEPTED, title, location, description};
    }

    private static MeetingLookCalendar.Candidate select(String hint, Object[]... rows) {
        int[] row = {-1};
        Cursor cursor = (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getColumnIndexOrThrow":
                            int column = COLUMNS.indexOf(args[0]);
                            if (column < 0) throw new AssertionError("unexpected calendar column");
                            return column;
                        case "moveToNext": return ++row[0] < rows.length;
                        case "getLong":
                        case "getInt":
                        case "getString": return rows[row[0]][(Integer) args[0]];
                        default: throw new AssertionError("unexpected cursor operation");
                    }
                });
        return MeetingLookCalendar.select(cursor, NOW, hint);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        Object[] ongoing = event(-5, 10, " Design review ", "Zoom (" + INVITE + ")",
                "<a href=\"" + INVITE + "\">Join</a>");
        Object[] upcoming = event(30, 40, "Interview", OTHER_INVITE, null);
        MeetingLookCalendar.Candidate current = select(null, ongoing);
        check(current != null && INVITE.equals(current.url) && "Design review".equals(current.title)
                && current.startTimeMs == NOW - 5 * MINUTE, "ongoing meeting identity or start changed");
        check(select(null, ongoing, upcoming) == null, "ambiguous window selected a meeting");
        check(select(" interview ", ongoing, upcoming).url.equals(OTHER_INVITE), "exact title did not select event");
        check(select("Design", ongoing) == null, "partial hint selected an unrelated title");
        check(select("Unrelated", upcoming) == null, "missing hint match fell back to a different meeting");
        check(select("Design review", ongoing, event(6, 18, "Design review", OTHER_INVITE, null)) == null,
                "multiple exact titles selected a meeting");
        check(select("Interview", upcoming).startTimeMs == NOW + 30 * MINUTE, "30 minute boundary was excluded");
        check(select(null, event(31, 40, "Later", INVITE, null)) == null, "outside the window");
        check(select(null, event(-30, 0, "Finished", INVITE, null)) == null, "already finished");
        Object[] allDay = event(-30, 60, "All day", INVITE, null);
        allDay[2] = 1;
        Object[] cancelled = event(5, 15, "Cancelled", INVITE, null);
        cancelled[3] = Events.STATUS_CANCELED;
        Object[] declined = event(5, 15, "Declined", INVITE, null);
        declined[4] = Attendees.ATTENDEE_STATUS_DECLINED;
        check(select(null, allDay, cancelled, declined) == null, "non-attending or untimed event was used");
        check(select(null, event(0, 15, "Two links", INVITE, OTHER_INVITE), ongoing) == null,
                "meeting with competing links did not block automatic selection");
        check(select(null, event(0, 15, "Unsupported", "https://zoom.us.evil/j/123456789",
                "https://zoom.us/j/123456789?pwd=x&action=join https://evil.invalid/" + INVITE)) == null,
                "invalid invitation extracted from lookalike, extra parameters or nested URL");
        check(select(null) == null, "empty calendar produced an invitation");
        System.out.println("Meeting Look calendar selection passed");
    }
}

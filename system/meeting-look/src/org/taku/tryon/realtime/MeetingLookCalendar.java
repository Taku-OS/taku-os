// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.ContentResolver;
import android.database.Cursor;
import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Instances;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Finds an existing invitation in the user's visible local Android calendars. */
final class MeetingLookCalendar {
    private static final long LOOKAHEAD_MS = TimeUnit.MINUTES.toMillis(30);
    private static final String[] PROJECTION = {Instances.BEGIN, Instances.END, Instances.ALL_DAY,
            Instances.STATUS, Instances.SELF_ATTENDEE_STATUS, Instances.TITLE,
            Instances.EVENT_LOCATION, Instances.DESCRIPTION};
    private static final Pattern HTTPS_TOKEN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_/:.@%?=&+-])https://[^\\s\\p{Z}<>\"']+");
    private static final String TRAILING_PUNCTUATION = ")]},，。；、）】」』";

    static final class Candidate {
        final String url, title;
        final long startTimeMs;

        Candidate(String url, String title, long startTimeMs) {
            this.url = url;
            this.title = title;
            this.startTimeMs = startTimeMs;
        }
    }

    private MeetingLookCalendar() { }

    /** Call off the main thread after checking READ_CALENDAR. Null means no unique match. */
    static Candidate find(ContentResolver resolver, long nowMs, String titleHint) {
        try (Cursor instances = Instances.query(resolver, PROJECTION, nowMs, nowMs + LOOKAHEAD_MS)) {
            return instances == null ? null : select(instances, nowMs, titleHint);
        }
    }

    static Candidate select(Cursor instances, long nowMs, String titleHint) {
        int begin = instances.getColumnIndexOrThrow(Instances.BEGIN);
        int end = instances.getColumnIndexOrThrow(Instances.END);
        int allDay = instances.getColumnIndexOrThrow(Instances.ALL_DAY);
        int status = instances.getColumnIndexOrThrow(Instances.STATUS);
        int attendeeStatus = instances.getColumnIndexOrThrow(Instances.SELF_ATTENDEE_STATUS);
        int title = instances.getColumnIndexOrThrow(Instances.TITLE);
        int location = instances.getColumnIndexOrThrow(Instances.EVENT_LOCATION);
        int description = instances.getColumnIndexOrThrow(Instances.DESCRIPTION);
        String hint = titleHint == null ? "" : titleHint.trim();
        Candidate result = null;
        while (instances.moveToNext()) {
            long startTime = instances.getLong(begin), endTime = instances.getLong(end);
            if (instances.getInt(allDay) != 0 || instances.getInt(status) == Events.STATUS_CANCELED
                    || instances.getInt(attendeeStatus) == Attendees.ATTENDEE_STATUS_DECLINED
                    || endTime <= nowMs || endTime <= startTime || startTime > nowMs + LOOKAHEAD_MS) continue;
            String eventTitle = instances.getString(title);
            try { eventTitle = new ZoomMeetingLink(null, eventTitle).title; }
            catch (IllegalArgumentException invalidTitle) { eventTitle = ""; }
            if (!hint.isEmpty() && !hint.equalsIgnoreCase(eventTitle)) continue;

            Set<String> invitations = new LinkedHashSet<>();
            addInvitations(instances.getString(location), invitations);
            addInvitations(instances.getString(description), invitations);
            if (invitations.isEmpty()) continue;
            if (result != null || invitations.size() != 1) return null;
            result = new Candidate(invitations.iterator().next(), eventTitle, startTime);
        }
        return result;
    }

    private static void addInvitations(String text, Set<String> invitations) {
        if (text == null) return;
        Matcher tokens = HTTPS_TOKEN.matcher(text);
        while (invitations.size() < 2 && tokens.find()) {
            int end = tokens.end();
            while (end > tokens.start() && TRAILING_PUNCTUATION.indexOf(text.charAt(end - 1)) >= 0) end--;
            try { invitations.add(new ZoomMeetingLink(text.substring(tokens.start(), end), null).url); }
            catch (IllegalArgumentException invalidInvitation) { }
        }
    }
}

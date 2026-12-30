package org.agentos.assistant;

import android.Manifest;
import android.app.AlarmManager;
import android.app.AppOpsManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.UserManager;
import android.provider.CalendarContract;
import android.util.Log;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The `calendar` proactive event source: reads upcoming instances from the system calendar provider
 * (the Assistant already holds READ_CALENDAR) and publishes each meeting once as it comes within 15
 * minutes. The task service deduplicates across process restarts.
 */
public final class CalendarEventSource extends BroadcastReceiver {
    static final String SCAN = "org.agentos.assistant.CALENDAR_EVENT_SCAN";
    private static final String TAG = "TakuEvents";
    private static final Set<CalendarEventWindow.Instance> published = new HashSet<>();
    private static final String[] INSTANCE = {
            CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.TITLE, CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.ORGANIZER, CalendarContract.Instances.CALENDAR_ID, CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
            CalendarContract.Instances.SELF_ATTENDEE_STATUS};
    private static final String[] ATTENDEE = {
            CalendarContract.Attendees.ATTENDEE_NAME, CalendarContract.Attendees.ATTENDEE_EMAIL, CalendarContract.Attendees.ATTENDEE_STATUS};

    @Override public void onReceive(Context context, Intent intent) {
        PendingResult pending = goAsync();
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try { scan(app); }
            catch (Exception failure) { Log.w(TAG, "Calendar event scan failed", failure); }
            finally { pending.finish(); }
        }, "calendar-events").start();
    }

    // The Assistant runs as the system UID. A process-level permission check
    // can still succeed after the user revokes the package's calendar grant.
    static boolean canRead(Context context) {
        String name=context.getPackageName();
        if(context.getPackageManager().checkPermission(Manifest.permission.READ_CALENDAR,name)
                !=PackageManager.PERMISSION_GRANTED)return false;
        int mode=context.getSystemService(AppOpsManager.class).checkOpNoThrow(
                AppOpsManager.OPSTR_READ_CALENDAR,android.os.Process.myUid(),name);
        return mode==AppOpsManager.MODE_ALLOWED;
    }

    static synchronized void scan(Context context) {
        long now = System.currentTimeMillis();
        UserManager users = context.getSystemService(UserManager.class);
        if (users != null && !users.isUserUnlocked()) return;
        if (!canRead(context)) {
            schedule(context, now + CalendarEventWindow.MAX_SLEEP_MS);
            return;
        }
        List<CalendarEventWindow.Instance> upcoming = new ArrayList<>();
        published.removeIf(instance -> !CalendarEventWindow.due(instance, now));
        boolean retry = false;
        Uri.Builder range = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(range, now - 60_000);
        ContentUris.appendId(range, now + CalendarEventWindow.LOOKAHEAD_MS);
        try (Cursor row = context.getContentResolver().query(range.build(), INSTANCE, CalendarContract.Instances.VISIBLE + "=1", null,
                CalendarContract.Instances.BEGIN + " ASC")) {
            while (row != null && row.moveToNext()) {
                CalendarEventWindow.Instance instance = new CalendarEventWindow.Instance(row.getLong(0), row.getLong(1), row.getInt(3) != 0,
                        row.getInt(9) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED);
                upcoming.add(instance);
                if (!CalendarEventWindow.due(instance, now) || published.contains(instance)) continue;
                try {
                    JSONObject fields = new JSONObject().put("eventId", instance.eventId()).put("begin", instance.begin())
                            .put("end", row.getLong(2)).put("allDay", instance.allDay()).put("title", text(row, 4))
                            .put("location", text(row, 5)).put("organizer", text(row, 6)).put("calendarId", row.getLong(7))
                            .put("calendarName", text(row, 8)).put("attendees", attendees(context, instance.eventId()));
                    enrich(context, instance, row.getLong(2), fields);
                    if (publish(fields)) published.add(instance);
                    else retry = true;
                } catch (Exception invalid) {
                    Log.w(TAG, "Calendar instance skipped", invalid);
                }
            }
        } catch (Exception unavailable) {
            Log.w(TAG, "Calendar provider unavailable", unavailable);
            retry = true;
        }
        schedule(context, CalendarEventWindow.nextScan(upcoming, now, retry));
    }

    private static void enrich(Context context, CalendarEventWindow.Instance instance, long end, JSONObject fields) {
        try {
            fields.put("meetingLink", CalendarStore.meetingLink(context, instance.eventId()));
        } catch (Exception failure) {
            Log.d(TAG, "Calendar meeting link unavailable");
        }
        try {
            JSONObject conflicts = CalendarStore.conflictSummary(context, instance.begin(), end, instance.eventId());
            fields.put("conflictCount", conflicts.getInt("conflictCount")).put("conflictTitles", conflicts.getJSONArray("conflictTitles"));
        } catch (Exception failure) {
            Log.d(TAG, "Calendar conflict summary unavailable");
        }
    }

    private static boolean publish(JSONObject fields) {
        try {
            Log.i(TAG, "Calendar context prepared: meetingLink=" + !fields.optString("meetingLink").isEmpty()
                    + " conflictCount=" + fields.optInt("conflictCount"));
            NativeClient.exchange(new JSONObject().put("op", "proactiveEventSource").put("producer", "org.agentos.assistant")
                    .put("source", "calendar").put("fields", fields), 10_000);
            Log.i(TAG, "Calendar event published");
            return true;
        } catch (Exception failure) {
            Log.w(TAG, "Calendar event not published: " + failure.getMessage());
            return false;
        }
    }

    private static JSONArray attendees(Context context, long eventId) {
        JSONArray out = new JSONArray();
        try (Cursor row = CalendarContract.Attendees.query(context.getContentResolver(), eventId, ATTENDEE)) {
            while (row != null && row.moveToNext() && out.length() < 50) {
                int status = row.getInt(2);
                out.put(new JSONObject().put("name", text(row, 0)).put("email", text(row, 1)).put("status",
                        status == CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED ? "accepted"
                                : status == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED ? "declined"
                                : status == CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE ? "tentative" : "none"));
            }
        } catch (Exception unavailable) {
            Log.w(TAG, "Calendar attendees unavailable", unavailable);
        }
        return out;
    }

    private static String text(Cursor row, int column) {
        return row.isNull(column) ? "" : row.getString(column);
    }

    private static void schedule(Context context, long at) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        if (alarms == null) return;
        PendingIntent wake = PendingIntent.getBroadcast(context, 0, new Intent(context, CalendarEventSource.class).setAction(SCAN),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            if (alarms.canScheduleExactAlarms()) { alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wake); return; }
        } catch (SecurityException notExact) {
            // Fall through to an inexact alarm: Android may defer it, the 15-minute window absorbs most of that.
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wake);
    }
}

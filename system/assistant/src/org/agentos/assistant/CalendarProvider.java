package org.agentos.assistant;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Permission-checked device calendar API. All operations use the same CalendarContract records as the GUI. */
public final class CalendarProvider extends ContentProvider {
    private final CalendarJobs jobs = new CalendarJobs();

    @Override public boolean onCreate() {
        CalendarChangeObserverJob.arm(getContext());
        CalendarChangeObserverJob.request(getContext(), "boot");
        return true;
    }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        JSONObject answer;
        try {
            int callingUid = Binder.getCallingUid();
            if (arg != null && arg.length() > 32000) throw new IllegalArgumentException("CALENDAR_REQUEST_TOO_LARGE");
            JSONObject input = new JSONObject(arg == null ? "{}" : arg);
            Context context = getContext();
            authorize(context, callingUid, method, input);
            long identity = Binder.clearCallingIdentity();
            try {
                if ("job_status".equals(method)) {
                    answer = jobs.status(callingUid, input);
                } else {
                    CalendarJobs.Kind kind = CalendarJobs.kind(method, input);
                    answer = kind == null ? execute(context, method, input)
                            : jobs.submit(callingUid, kind, () -> execute(context, method, input));
                }
            }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception e) {
            answer = failure(method, e);
        }
        Bundle out = new Bundle(); out.putString("result",answer.toString()); return out;
    }

    private static void authorize(Context context, int callingUid, String method, JSONObject input) {
        // Calendars, event IDs and OAuth state belong to the device account, not to an
        // arbitrary app UID. A broad root/control grant is not account ownership.
        if (!AppPermissionCatalog.isSystemOrShellUid(callingUid)
                && !AppPermissionCatalog.isPlatformSignedUid(context, callingUid)) {
            throw new SecurityException("CALENDAR_PERMISSION_DENIED");
        }
        AppPermissionProvider.enforceLocal(context, callingUid, AppPermissionCatalog.SCOPE_TAKU_CONTROL);
    }

    private static JSONObject execute(Context context, String method, JSONObject input) {
        try {
            Object result;
            if (method.equals("calendar_changes_status")) {
                if (input.length() != 0) throw new IllegalArgumentException("CALENDAR_ARGUMENT_INVALID");
                result = CalendarChangeEventPublisher.status(context);
            } else result = method.startsWith("departure_")
                    ? DepartureCoordinator.call(context, method, input) : CalendarStore.call(context, method, input);
            JSONObject answer = new JSONObject().put("ok", true).put("result", result);
            if (method.equals("create") || method.equals("update") || method.equals("delete") || method.equals("respond"))
                context.sendBroadcast(new Intent(context, CalendarEventSource.class).setAction(CalendarEventSource.SCAN));
            if (answer.toString().getBytes(StandardCharsets.UTF_8).length > 450000)
                throw new IllegalArgumentException("CALENDAR_RESULT_TOO_LARGE_NARROW_QUERY");
            return answer;
        } catch (Exception e) {
            return failure(method, e);
        }
    }

    private static JSONObject failure(String method, Exception error) {
        String code = error instanceof SecurityException ? "CALENDAR_PERMISSION_DENIED" : error.getMessage();
        boolean known = code != null && code.matches("[A-Z][A-Z0-9_]{2,80}");
        if (!known) android.util.Log.w("TakuCalendar", "Calendar method failed: " + method + " (" + error.getClass().getSimpleName() + ")");
        return EventSourceProvider.error(known ? code : "CALENDAR_PROVIDER_ERROR");
    }
    @Override public Cursor query(Uri u,String[] p,String s,String[] a,String sort) { throw new UnsupportedOperationException("Use call"); }
    @Override public String getType(Uri u) { return "application/vnd.taku.calendar+json"; }
    @Override public Uri insert(Uri u,ContentValues v) { throw new UnsupportedOperationException("Use call"); }
    @Override public int update(Uri u,ContentValues v,String s,String[] a) { throw new UnsupportedOperationException("Use call"); }
    @Override public int delete(Uri u,String s,String[] a) { throw new UnsupportedOperationException("Use call"); }
}

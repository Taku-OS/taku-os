package org.agentos.assistant;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import org.json.JSONObject;

/** Permission-checked device calendar API. All operations use the same CalendarContract records as the GUI. */
public final class CalendarProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        JSONObject answer;
        try {
            int callingUid = Binder.getCallingUid();
            AppPermissionProvider.enforceLocal(getContext(), callingUid, AppPermissionCatalog.SCOPE_TAKU_CONTROL);
            if (("oauth_configure".equals(method) || "oauth_start".equals(method)
                    || "oauth_complete".equals(method) || "oauth_clear".equals(method))
                    && callingUid != 0 && callingUid != 1000 && callingUid != 2000) {
                throw new SecurityException("CALENDAR_OAUTH_ADMIN_REQUIRED");
            }
            if (arg != null && arg.length() > 32000) throw new IllegalArgumentException("CALENDAR_REQUEST_TOO_LARGE");
            JSONObject input = new JSONObject(arg == null ? "{}" : arg);
            long identity = Binder.clearCallingIdentity();
            try {
                answer = new JSONObject().put("ok",true).put("result",CalendarStore.call(getContext(),method,input));
                if (method.equals("create") || method.equals("update") || method.equals("delete") || method.equals("respond"))
                    getContext().sendBroadcast(new Intent(getContext(), CalendarEventSource.class).setAction(CalendarEventSource.SCAN));
                if (answer.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 450000)
                    throw new IllegalArgumentException("CALENDAR_RESULT_TOO_LARGE_NARROW_QUERY");
            }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception e) {
            String code = e instanceof SecurityException ? "CALENDAR_PERMISSION_DENIED" : e.getMessage();
            boolean known = code != null && code.matches("[A-Z][A-Z0-9_]{2,80}");
            if (!known) android.util.Log.w("TakuCalendar", "Calendar method failed: " + method + " (" + e.getClass().getSimpleName() + ")");
            answer = EventSourceProvider.error(known ? code : "CALENDAR_PROVIDER_ERROR");
        }
        Bundle out = new Bundle(); out.putString("result",answer.toString()); return out;
    }
    @Override public Cursor query(Uri u,String[] p,String s,String[] a,String sort) { throw new UnsupportedOperationException("Use call"); }
    @Override public String getType(Uri u) { return "application/vnd.taku.calendar+json"; }
    @Override public Uri insert(Uri u,ContentValues v) { throw new UnsupportedOperationException("Use call"); }
    @Override public int update(Uri u,ContentValues v,String s,String[] a) { throw new UnsupportedOperationException("Use call"); }
    @Override public int delete(Uri u,String s,String[] a) { throw new UnsupportedOperationException("Use call"); }
}

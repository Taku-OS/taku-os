package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.UserManager;
import org.json.JSONObject;

/** Read-only activity queries. Validate the caller on submission and on every poll. */
public final class ActivityHistoryProvider extends ContentProvider {
    private static final NativeProviderJobs JOBS = new NativeProviderJobs("ActivityHistory", 4, 2);

    @Override public boolean onCreate() { return true; }

    private void enforceCaller() {
        NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "ACTIVITY_PERMISSION_DENIED");
    }

    static void checkProfile(Context context) {
        UserManager users = context.getSystemService(UserManager.class);
        if (!users.isUserForeground()) throw new SecurityException("USAGE_CURRENT_USER_ONLY");
        if (!users.isUserUnlocked()) throw new SecurityException("USAGE_USER_LOCKED");
    }

    private static JSONObject execute(Context context, String method, JSONObject input) throws Exception {
        checkProfile(context);
        long revision = AppBudgetAccess.read(context).revision();
        if (revision < 0) throw new SecurityException("APP_NOT_ALLOWED");
        var sources = new ActivityHistorySources(context);
        JSONObject result = "sessions".equals(method) ? AppUsageSessions.query(context, input)
                : ActivityHistoryStore.query(input, sources);
        checkProfile(context);
        // Keep the policy revision inside the UID-bound ticket, never in the public result.
        return new JSONObject().put("policyRevision", revision).put("visitRevision",sources.visitRevision).put("data", result);
    }

    static JSONObject dispatch(Context context, int uid, String method, JSONObject input) throws Exception {
        if (!"sessions".equals(method) && !"list".equals(method) && !NativeProviderJobs.handles(method))
            throw new IllegalArgumentException("ACTIVITY_METHOD_UNSUPPORTED");
        checkProfile(context);
        JSONObject response = JOBS.call(uid, method, input, null, true, () -> execute(context, method, input));
        if (response.optBoolean("pending")) return response;
        // A user may revoke access after a query finished but before the client polls.
        if (AppBudgetAccess.read(context).revision() != response.getLong("policyRevision"))
            throw new SecurityException("APP_NOT_ALLOWED");
        if (response.has("visitRevision")) HistoryRecords.checkVisits(context,response.getString("visitRevision"));
        checkProfile(context);
        return response.getJSONObject("data");
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        enforceCaller();
        int uid = Binder.getCallingUid();
        JSONObject answer;
        try {
            JSONObject input = NativeAppAccess.parseRequest(arg, 8192);
            long identity = Binder.clearCallingIdentity();
            try { answer = NativeAppAccess.ok(dispatch(getContext(), uid, method, input)); }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception failure) {
            String code = failure.getMessage();
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{2,80}"))
                code = failure instanceof SecurityException ? "ACTIVITY_PERMISSION_DENIED" : "ACTIVITY_QUERY_FAILED";
            answer = NativeAppAccess.error(code, code);
        }
        Bundle out = new Bundle();
        out.putString("result", answer.toString());
        return out;
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public String getType(Uri u) { enforceCaller(); return "application/vnd.taku.activity-history+json"; }
    @Override public Uri insert(Uri u, ContentValues v) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int delete(Uri u, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
}

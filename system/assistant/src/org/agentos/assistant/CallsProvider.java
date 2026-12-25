package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import org.json.JSONObject;

/** Trusted local call-log access, with authorization before parsing or identity changes. */
public final class CallsProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Context context = getContext();
        enforceCaller();
        JSONObject answer;
        try {
            JSONObject input = NativeAppAccess.parseRequest(arg, 32_000);
            long identity = Binder.clearCallingIdentity();
            try { answer = NativeAppAccess.ok(CallsStore.call(context, method, input)); }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception failure) {
            String code = failure instanceof SecurityException ? "CALLS_PERMISSION_DENIED" : failure.getMessage();
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{2,80}")) code = "CALLS_PROVIDER_ERROR";
            answer = NativeAppAccess.error(code, code);
        }
        Bundle out = new Bundle(); out.putString("result", answer.toString()); return out;
    }

    private void enforceCaller() { NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CALLS_PERMISSION_DENIED"); }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public String getType(Uri u) { enforceCaller(); return "application/vnd.taku.calls+json"; }
    @Override public Uri insert(Uri u, ContentValues v) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int delete(Uri u, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
}

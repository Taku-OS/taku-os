package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import org.json.JSONObject;

/** Installed packages and permission management are trusted-only, before parsing or changing Binder identity. */
public final class AppsProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    private void enforceCaller() {
        NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "APPS_PERMISSION_DENIED");
    }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        enforceCaller();
        JSONObject answer;
        try {
            JSONObject input = NativeAppAccess.parseRequest(arg, 32_000);
            long identity = Binder.clearCallingIdentity();
            try { answer = NativeAppAccess.ok(AppsStore.call(getContext(), method, input)); }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception failure) {
            String code = failure instanceof SecurityException ? "APPS_PERMISSION_DENIED" : failure.getMessage();
            if (code == null || !AppsLogic.ERRORS.contains(code)) code = "APPS_PROVIDER_ERROR";
            answer = NativeAppAccess.error(code, code);
        }
        Bundle out = new Bundle(); out.putString("result", answer.toString()); return out;
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public String getType(Uri u) { enforceCaller(); return "application/vnd.taku.apps+json"; }
    @Override public Uri insert(Uri u, ContentValues v) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int delete(Uri u, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
}

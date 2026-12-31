package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import org.json.JSONObject;

/** Hardware and shared photos are trusted-only, before parsing or changing Binder identity. */
public final class CameraProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    private void enforceCaller() {
        NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CAMERA_PERMISSION_DENIED");
    }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        enforceCaller();
        JSONObject answer;
        try {
            int uid = Binder.getCallingUid();
            JSONObject input = NativeAppAccess.parseRequest(arg, 32_000);
            long identity = Binder.clearCallingIdentity();
            try { answer = NativeAppAccess.ok(CameraStore.call(getContext(), uid, method, input)); }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception failure) {
            String code = failure instanceof SecurityException && !"MICROPHONE_PERMISSION_DENIED".equals(failure.getMessage()) ? "CAMERA_PERMISSION_DENIED" : failure.getMessage();
            if (code == null || !CameraLogic.ERRORS.contains(code)) code = "CAMERA_PROVIDER_ERROR";
            answer = NativeAppAccess.error(code, code);
        }
        Bundle out = new Bundle(); out.putString("result", answer.toString()); return out;
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public String getType(Uri u) { enforceCaller(); return "application/vnd.taku.camera+json"; }
    @Override public Uri insert(Uri u, ContentValues v) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int delete(Uri u, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
}

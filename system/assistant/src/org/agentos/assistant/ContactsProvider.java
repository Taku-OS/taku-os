package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import org.json.JSONObject;

/** Trusted contact access; authorize before parsing or adopting the Assistant's identity. */
public final class ContactsProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Context context = getContext();
        NativeAppAccess.enforceTrustedCaller(context, Binder.getCallingUid(), "CONTACTS_PERMISSION_DENIED");
        JSONObject answer;
        try {
            JSONObject input = NativeAppAccess.parseRequest(arg, 32_000);
            long identity = Binder.clearCallingIdentity();
            try { answer = NativeAppAccess.ok(ContactsStore.call(context, method, input)); }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception failure) {
            String code = failure instanceof SecurityException ? "CONTACTS_PERMISSION_DENIED" : failure.getMessage();
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{2,80}")) {
                android.util.Log.w("TakuContacts", "Contacts method failed: " + method + " (" + failure.getClass().getSimpleName() + ")");
                code = "CONTACTS_PROVIDER_ERROR";
            }
            answer = NativeAppAccess.error(code, code);
        }
        Bundle out = new Bundle(); out.putString("result", answer.toString()); return out;
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { throw new UnsupportedOperationException("Use call"); }
    @Override public String getType(Uri u) { return "application/vnd.taku.contacts+json"; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException("Use call"); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException("Use call"); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException("Use call"); }
}

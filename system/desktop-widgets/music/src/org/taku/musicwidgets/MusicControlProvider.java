package org.taku.musicwidgets;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONException;
import org.json.JSONObject;

/** Private to clients of the platform-signed agent gateway. Home authenticates its own caller before relaying. */
public final class MusicControlProvider extends ContentProvider {
    private final Binder lifetime = new Binder();

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Context context = getContext();
        context.enforceCallingOrSelfPermission("org.agentos.permission.AGENT_CLIENT", "Signed music client required");
        long identity = Binder.clearCallingIdentity();
        JSONObject reply = new JSONObject();
        try {
            JSONObject args = arg == null ? new JSONObject() : new JSONObject(arg);
            JSONObject result;
            switch (method) {
                case "observe":
                case "refresh":
                    new Handler(Looper.getMainLooper()).post(() -> Widget.all(context));
                    result = new JSONObject();
                    break;
                case "configure": {
                    int id = args.getInt("appWidgetId");
                    String source = Bindings.configure(context, id, args.has("source") ? args.getString("source") : null);
                    new Handler(Looper.getMainLooper()).post(() -> Widget.one(context, id));
                    result = new JSONObject().put("appWidgetId", id).put("source", source);
                    break;
                }
                case "link-mv":
                    result = VideoSource.linkRequested(context, args);
                    break;
                default:
                    throw new Bindings.Failure("UNKNOWN_METHOD", "Expected configure, refresh or link-mv");
            }
            reply.put("ok", true).put("result", result);
        } catch (JSONException | Bindings.Failure error) {
            try {
                reply.put("ok", false).put("code", error instanceof Bindings.Failure ?
                    ((Bindings.Failure) error).code : "INVALID_ARGUMENT").put("message", error.getMessage());
            } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        Bundle out = new Bundle();
        if ("observe".equals(method)) out.putBinder("lifetime", lifetime);
        out.putString("result", reply.toString());
        return out;
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri u) { return null; }
}

package org.agentos.generated.figurine;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Agent's interface to this figurine: `content call --uri content://<package>.agent`. It reads
 * and changes the same settings as the viewer and exports through the viewer's own pipeline. Only
 * root, system, shell, this app and platform-signed callers are served. The App Permission Center
 * cannot vouch for other apps here: it answers only platform-signed hosts, and a local app is
 * signed with the device's own key.
 */
public final class AgentProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        if (!trusted(Binder.getCallingUid())) {
            out.putString("result", failure("PERMISSION_DENIED", "Only the Agent, system, shell and root may call this").toString());
            return out;
        }
        long identity = Binder.clearCallingIdentity();
        try {
            out.putString("result", answer(method == null ? "" : method, arg).toString());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        return out;
    }

    private JSONObject answer(String method, String arg) throws JSONException {
        switch (method) {
            case "get" -> {
                if (!noArguments(arg)) return failure("INVALID_ARGUMENT", "get takes no arguments");
                JSONObject result = new JSONObject().put("package", getContext().getPackageName())
                        .put("viewer", AgentExports.viewerState()).put("settings", FigurineSettings.read(getContext()));
                return ok(result.put("title", title()));
            }
            case "set" -> {
                return FigurineSettings.change(getContext(), arg);
            }
            case "export" -> {
                if (!noArguments(arg)) return failure("INVALID_ARGUMENT", "export takes no arguments");
                try {
                    return ok(AgentExports.start());
                } catch (AgentExports.Refused refused) {
                    JSONObject reply = failure(refused.code, refused.getMessage());
                    if ("VIEWER_REQUIRED".equals(refused.code)) {
                        reply.put("agentCommand", "am start -n " + getContext().getPackageName() + "/.MainActivity");
                    }
                    return reply;
                }
            }
            case "export/status" -> {
                String id;
                try {
                    JSONObject params = new JSONObject(arg == null ? "" : arg);
                    id = params.getString("requestId");
                    if (params.length() != 1) throw new JSONException("extra arguments");
                } catch (JSONException malformed) {
                    return failure("INVALID_ARGUMENT", "Pass {\"requestId\":\"…\"}");
                }
                JSONObject status = AgentExports.status(id);
                return status == null ? failure("EXPORT_NOT_FOUND", "No recent export has that requestId") : ok(status);
            }
            default -> {
                return failure("UNKNOWN_METHOD", "Methods: get, set, export, export/status");
            }
        }
    }

    // Root, system, shell, this app and components signed like the platform (package "android").
    private boolean trusted(int uid) {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == Process.SHELL_UID || uid == Process.myUid()) return true;
        PackageManager packages = getContext().getPackageManager();
        String[] names = packages.getPackagesForUid(uid);
        if (names != null) for (String name : names) {
            if (packages.checkSignatures("android", name) == PackageManager.SIGNATURE_MATCH) return true;
        }
        return false;
    }

    private static boolean noArguments(String arg) {
        if (arg == null) return true;
        try {
            return new JSONObject(arg).length() == 0;
        } catch (JSONException malformed) {
            return false;
        }
    }

    // The title the build packaged next to the model.
    private String title() throws JSONException {
        try (InputStream in = getContext().getAssets().open("figurine/figurine.json")) {
            return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getString("title");
        } catch (IOException e) {
            throw new IllegalStateException("The packaged figurine description is missing", e);
        }
    }

    private static JSONObject ok(JSONObject result) {
        try {
            return new JSONObject().put("ok", true).put("result", result);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static JSONObject failure(String code, String message) {
        try {
            return new JSONObject().put("ok", false).put("code", code).put("error", message);
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        throw new UnsupportedOperationException("Use content call");
    }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Use content call"); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
        throw new UnsupportedOperationException("Use content call");
    }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException("Use content call"); }
}

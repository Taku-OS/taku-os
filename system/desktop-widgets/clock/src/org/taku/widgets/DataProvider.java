package org.taku.widgets;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import org.json.JSONObject;
import org.taku.widgetkit.CallerAccess;

/** GUI and local Agents use the same shelf state and validation. */
public final class DataProvider extends ContentProvider {
    private static final ShelfWriteLimit WRITES = new ShelfWriteLimit();

    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        int uid = Binder.getCallingUid();
        if (!CallerAccess.allowed(getContext(), uid, method)) {
            out.putString("result", method != null && method.startsWith("music/")
                    ? "{\"ok\":false,\"code\":\"PERMISSION_DENIED\",\"error\":\"Music shelf requires a trusted caller\"}"
                    : CallerAccess.denied());
            return out;
        }
        if (("music/pin".equals(method) || "music/pin-current".equals(method) || "music/add-link".equals(method))
                && !WRITES.allow(uid, android.os.SystemClock.elapsedRealtime())) {
            out.putString("result", "{\"ok\":false,\"code\":\"RATE_LIMITED\",\"error\":\"Too many shelf writes\"}");
            return out;
        }
        long token = Binder.clearCallingIdentity();
        try {
            Context context = getContext();
            JSONObject params = new JSONObject("get".equals(method) || arg == null ? "{}" : arg);
            JSONObject result;
            switch (method) {
                case "get": result = ClockData.read(context).put("musicShelf", new JSONObject()
                    .put("uri", "content://org.taku.widgets.data").put("readMethod", "music/get").put("helpMethod", "music/help")); break;
                case "help":
                case "music/help": result = new JSONObject().put("version", 2)
                    .put("methods", new org.json.JSONArray(new String[]{"music/get", "music/ui", "music/pin-current", "music/pin", "music/remove", "music/add-link", "music/open", "music/play", "music/toggle"}))
                    .put("slotRange", "0..8; -1 selects first empty slot for pin")
                    .put("parameters", new JSONObject().put("music/pin-current", "slot,sourcePackage?,expectedId?").put("music/pin", "slot,id,expectedId?")
                        .put("music/remove", "slot,expectedId?").put("music/add-link", "slot,link,expectedId?").put("music/open", "slot or id (optional)")
                        .put("music/play", "id").put("music/toggle", "id"))
                    .put("expectedId", "Optional slot identity from music/get: null or omitted preserves unconditional writes; empty string requires an empty slot; mismatches return SHELF_CHANGED. Already-pinned songs return their existing slot without overwriting the target.")
                    .put("sources", "Spotify and YouTube Music. music/get returns currents and queue entries with sourcePackage and sourceUri. Only queues exposed by active MediaSessions are available.")
                    .put("links", "Spotify track URL/URI, YouTube Music or YouTube watch URL, or youtu.be video URL")
                    .put("errors", "TRACK_LINK_REQUIRED, SHELF_FULL, SHELF_CHANGED, INVALID_SLOT, RECORD_NOT_FOUND, NO_MEDIA_SESSION, UNSUPPORTED_SOURCE, RATE_LIMITED")
                    .put("spotifyLikedImport", "Unavailable without developer Client ID")
                    .put("foregroundActions", "open/play/toggle return agentCommand; execute it to open the source app or control the selected track without a player page"); break;
                case "music/get": result = MusicShelfStore.read(context); break;
                case "music/ui": result = new JSONObject().put("supported", false)
                    .put("reason", "PRIMARY_ONLY_NO_PLAYER").put("surface", "widget-and-native-dialogs"); break;
                case "music/pin-current": result = MusicShelfStore.pinCurrent(context, params.getInt("slot"), params.optString("sourcePackage"), expectedId(params)); break;
                case "music/pin": result = MusicShelfStore.pin(context, params.getInt("slot"), params.getString("id"), expectedId(params)); break;
                case "music/remove": result = MusicShelfStore.remove(context, params.getInt("slot"), expectedId(params)); break;
                case "music/add-link": result = MusicShelfStore.addLink(context, params.getInt("slot"), params.getString("link"), expectedId(params)); break;
                case "music/open": result = musicActivity(params, "open"); break;
                case "music/play": result = musicActivity(params, "play"); break;
                case "music/toggle": result = musicActivity(params, "toggle"); break;
                case "command": result = command(context, params.getString("command")); break;
                default: throw new IllegalArgumentException("UNKNOWN_METHOD");
            }
            out.putString("result", new JSONObject().put("ok", true).put("result", result).toString());
        } catch (Exception error) {
            try { out.putString("result", new JSONObject().put("ok", false).put("error", error.getMessage()).toString()); }
            catch (Exception ignored) { out.putString("result", "{\"ok\":false,\"error\":\"RESPONSE_UNAVAILABLE\"}"); }
        } finally { Binder.restoreCallingIdentity(token); }
        return out;
    }

    private static String expectedId(JSONObject params) throws Exception {
        return params.isNull("expectedId") ? null : params.getString("expectedId");
    }

    private JSONObject musicActivity(JSONObject params, String action) throws Exception {
        String id = params.optString("id");
        if (!id.isEmpty()) MusicShelfStore.get(getContext(), id);
        int slot = params.optInt("slot", -1);
        if (slot < -1 || slot > 8) throw new IllegalArgumentException("SLOT_OUT_OF_RANGE");
        String command = "am start -n org.taku.widgets/.MusicShelfActionsActivity --es action " + quote(action);
        if (!id.isEmpty()) command += " --es recordId " + quote(id);
        if (slot >= 0) command += " --ei slot " + slot;
        return new JSONObject().put("effect", "activity-launch-required").put("agentCommand", command);
    }

    private JSONObject command(Context context, String command) throws Exception {
        if ("alarms".equals(command)) {
            Intent intent = ClockData.alarmIntent(context);
            return new JSONObject().put("effect", "activity-launch-required").put("action", intent.getAction())
                .put("agentCommand", "am start -a " + intent.getAction());
        }
        if (ClockData.requiresActivity(command)) {
            if ("clock".equals(command)) ClockData.clockIntent(context);
            Intent intent = ClockData.actionIntent(context, command);
            return new JSONObject().put("effect", "activity-launch-required").put("action", intent.getAction())
                .put("agentCommand", "am start -n org.taku.widgets/.WidgetActionActivity -a " + intent.getAction());
        }
        ClockData.command(context, command);
        return new JSONObject().put("effect", command);
    }

    private static String quote(String value) { return "'" + value.replace("'", "'\\''") + "'"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { throw new UnsupportedOperationException("Use content call music/get"); }
    @Override public String getType(Uri uri) { return "application/json"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Use music/pin"); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException("Use music/pin"); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException("Use music/remove"); }
}

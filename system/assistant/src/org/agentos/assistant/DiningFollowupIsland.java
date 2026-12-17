package org.agentos.assistant;

import android.app.NotificationManager;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.function.BooleanSupplier;

/** Card-only Island v2 presentation for the native confirmation notifications. */
final class DiningFollowupIsland {
    static final String EXTRA = "taku.island.v2";
    private static final String ISLAND = "content://com.android.systemui.island";

    private DiningFollowupIsland() {}

    static JSONObject payload(String title, String body, JSONArray actions, String primary)
            throws Exception {
        JSONObject expanded =
                new JSONObject()
                        .put("template", "basic")
                        .put("title", title)
                        .put("body", body)
                        .put("actions", actions);
        if (primary != null) expanded.put("primaryAction", primary).put("tapAction", primary);
        return new JSONObject().put("version", 2).put("timeoutS", 28_800).put("expanded", expanded);
    }

    static void expand(Context context, String tag, int id, BooleanSupplier stillCurrent) {
        expand(context.getApplicationContext(), tag, id, stillCurrent, 0);
    }

    private static void expand(
            Context context, String tag, int id, BooleanSupplier stillCurrent, int attempt) {
        new Handler(Looper.getMainLooper())
                .postDelayed(
                        () -> {
                            if (!stillCurrent.getAsBoolean()) return;
                            String key = notificationKey(context, tag, id);
                            if (key != null && island(context, "expand", key).optBoolean("ok")) return;
                            if (attempt < 20) expand(context, tag, id, stillCurrent, attempt + 1);
                        },
                        attempt == 0 ? 50 : 150);
    }

    /** SystemUI's key for this app's active [tag]/[id] notification, or null while it is not posted. */
    static String notificationKey(Context context, String tag, int id) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        for (var notification : manager.getActiveNotifications()) {
            if (notification.getId() == id
                    && tag.equals(notification.getTag())
                    && context.getPackageName().equals(notification.getPackageName()))
                return notification.getKey();
        }
        return null;
    }

    /** One island provider call; an empty answer while SystemUI is starting or unreachable. */
    static JSONObject island(Context context, String method, String arg) {
        try {
            Bundle response = context.getContentResolver().call(Uri.parse(ISLAND), method, arg, null);
            return new JSONObject(response == null ? "{}" : response.getString("json", "{}"));
        } catch (Exception unavailable) {
            return new JSONObject();
        }
    }
}

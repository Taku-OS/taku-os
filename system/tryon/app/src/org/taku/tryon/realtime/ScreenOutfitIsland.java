// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import org.json.JSONException;
import org.json.JSONObject;
import org.taku.tryon.R;

/** SystemUI owns both the cutout geometry and the expanded controls. No image leaves the app here. */
final class ScreenOutfitIsland {
    private static final Uri SYSTEM = Uri.parse("content://com.android.systemui.island");
    static final String CHANNEL = "tryon-camera";
    static final int ID = 401;

    private ScreenOutfitIsland() {}

    static boolean available(Context context) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null || !manager.areNotificationsEnabled()) return false;
            NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
            if (channel == null || channel.getImportance() == NotificationManager.IMPORTANCE_NONE) return false;
            return supported(context);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static boolean supported(Context context) {
        try {
            var provider = context.getPackageManager().resolveContentProvider(SYSTEM.getAuthority(), 0);
            if (provider == null || !"com.android.systemui".equals(provider.packageName)) return false;
            Uri uri = SYSTEM.buildUpon().appendPath("canShowIsland")
                    .appendQueryParameter("package", context.getPackageName()).build();
            try (var cursor = context.getContentResolver().query(uri, null, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst()) return false;
                JSONObject result = new JSONObject(cursor.getString(cursor.getColumnIndexOrThrow("json")));
                return result.optBoolean("ok") && result.optBoolean("enabled") && result.optBoolean("customAllowed");
            }
        } catch (RuntimeException | JSONException unavailable) {
            return false;
        }
    }

    // A successful notify() is not proof of acceptance. Only query our own notification,
    // and distinguish a missing activity from a publisher without permission to inspect it.
    static boolean rejected(Context context) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null || !manager.areNotificationsEnabled()) return true;
            for (var entry : manager.getActiveNotifications()) {
                if (entry.getId() != ID || entry.getTag() != null) continue;
                Bundle answer = context.getContentResolver().call(SYSTEM, "get", entry.getKey(), null);
                if (answer == null) return false;
                JSONObject reply = new JSONObject(answer.getString("json", "{}"));
                JSONObject item = reply.optJSONObject("activity");
                return "not_found".equals(reply.optString("error")) ||
                        (item != null && !item.isNull("fallback"));
            }
            return true;
        } catch (RuntimeException | JSONException unavailable) {
            return false;
        }
    }

    static Bundle extras(Context context, String label, PendingIntent stop, PendingIntent expand, boolean call) {
        Bundle pictures = new Bundle();
        pictures.putParcelable("eyes", Icon.createWithResource(context, R.drawable.tryon_island_mark));
        Bundle actions = new Bundle();
        actions.putParcelable("stop", new Notification.Action.Builder(null, "Stop try-on", stop).build());
        if (!call) actions.putParcelable("restore", new Notification.Action.Builder(null, "Show preview", expand).build());
        Bundle extras = new Bundle();
        extras.putString("taku.island.v2", ScreenOutfitStatus.payload(label, call));
        extras.putBundle("taku.island.pics", pictures);
        extras.putBundle("taku.island.actions", actions);
        return extras;
    }
}

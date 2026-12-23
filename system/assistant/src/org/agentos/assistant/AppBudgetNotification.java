package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

/** One bounded Android reminder per app. SystemUI reads the same notification for the island. */
final class AppBudgetNotification {
    private static final String LOG = "TakuAppBudget";
    private static final String CHANNEL = "app_usage_reminders";
    private static final String DAY = "taku.appBudget.day";
    private static final String TAG_PREFIX = "app-budget:";
    private static final int ID = 3184;

    private AppBudgetNotification() {}

    private static String clip(String text, int max) {
        return text.codePointCount(0, text.length()) <= max ? text
                : text.substring(0, text.offsetByCodePoints(0, max - 1)) + "…";
    }

    static JSONObject payload(String label, String pkg, int minutes, boolean zh) throws JSONException {
        // Labels come from other apps. Keep them single-line and within the island's text limits.
        String name = label.replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]+", " ").strip();
        if (name.isBlank()) name = pkg;
        String title = clip(name, 48) + (zh ? " · 使用时长提醒" : " · Daily reminder");
        String body = zh ? "今天的使用时长已达到 " + minutes + " 分钟，休息一下吧。"
                : "You reached your " + minutes + "-minute limit today. Time for a break?";
        // SystemUI also ellipsizes the end by pixel width, even inside the 16-code-point limit.
        // Keep the duration first so only the app name yields space on a narrow status bar.
        String duration = minutes + (zh ? "分钟 " : "m ");
        JSONObject pill = new JSONObject().put("type", "text")
                .put("text", duration + clip(name, 16 - duration.length()));
        JSONObject card = new JSONObject().put("template", "basic").put("title", title).put("body", body);
        return new JSONObject().put("version", 2).put("compact", new JSONObject().put("b", pill))
                .put("expanded", card).put("alert", true).put("timeoutS", 60);
    }

    /** True if already active or submitted to Android. The monitor persists the daily receipt. */
    static boolean post(Context context, String pkg, String day, int limitMinutes) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            String tag = TAG_PREFIX + pkg;
            for (var active : manager.getActiveNotifications()) {
                if (active.getId() != ID || !tag.equals(active.getTag())) continue;
                // Recover a crash between notify() and recording the receipt without re-alerting.
                if (day.equals(active.getNotification().extras.getString(DAY))) return true;
                manager.cancel(tag, ID); // New day while yesterday's notification is still active.
                break;
            }
            boolean zh = "zh".equals(context.getResources().getConfiguration().getLocales().get(0).getLanguage());
            manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                    zh ? "应用使用时长提醒" : "App usage reminders", NotificationManager.IMPORTANCE_HIGH));
            if (!manager.areNotificationsEnabled()
                    || manager.getNotificationChannel(CHANNEL).getImportance() == NotificationManager.IMPORTANCE_NONE) {
                Log.w(LOG, "App usage notifications disabled");
                return false;
            }
            PackageManager pm = context.getPackageManager();
            String label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            JSONObject payload = payload(label, pkg, limitMinutes, zh);
            JSONObject card = payload.getJSONObject("expanded");
            Bundle extras = new Bundle();
            extras.putString(DAY, day);
            extras.putString("taku.island.v2", payload.toString());
            manager.notify(tag, ID, new Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_taku)
                    .setColor(context.getColor(R.color.taku_brand))
                    .setCategory(Notification.CATEGORY_REMINDER)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setContentTitle(card.getString("title"))
                    .setContentText(card.getString("body"))
                    .setOnlyAlertOnce(true)
                    // IslandExtractor requires ongoing for publishers other than org.agentos.agent.
                    .setOngoing(true).setTimeoutAfter(5 * 60_000L)
                    .addExtras(extras).build());
            return true;
        } catch (Exception failure) {
            Log.w(LOG, "Cannot post app usage reminder: " + failure.getClass().getSimpleName());
            return false;
        }
    }

    static boolean hasActiveReminder(Context context) {
        var manager = context.getSystemService(NotificationManager.class);
        for (var notification : manager.getActiveNotifications()) {
            String tag = notification.getTag();
            if (notification.getId() == ID && tag != null && tag.startsWith(TAG_PREFIX)) return true;
        }
        return false;
    }

    static void cancel(Context context, String pkg) {
        try {
            context.getSystemService(NotificationManager.class).cancel(TAG_PREFIX + pkg, ID);
        } catch (RuntimeException failure) {
            Log.w(LOG, "Cannot cancel app usage reminder: " + failure.getClass().getSimpleName());
        }
    }
}

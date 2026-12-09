package org.taku.musicwidgets;

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import java.util.TreeMap;

final class Bindings {
    // Prefer an explicit pre-upgrade choice over a former dual-source subscription.
    // For conflicting explicit choices the oldest instance owns the source.
    static synchronized void migrate(Context context) {
        SharedPreferences prefs = Widget.prefs(context);
        if (prefs.getBoolean("exclusiveYoutubeVideo",false)) return;
        TreeMap<Integer,String> styles = new TreeMap<>();
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        for (Class<?> type : Widget.TYPES) {
            for (int id : manager.getAppWidgetIds(new ComponentName(context,type)))
                styles.put(id,Widget.kind(context,id));
        }
        if (styles.isEmpty()) return;
        String owner = "";
        for (int id : styles.keySet()) {
            if (!"entry".equals(styles.get(id)) && Sessions.Y.equals(prefs.getString(id+"source",""))) {
                owner = styles.get(id);
                break;
            }
        }
        SharedPreferences.Editor edit = prefs.edit();
        for (int id : styles.keySet()) {
            String style = styles.get(id), saved = prefs.getString(id+"source","");
            if ("entry".equals(style)) continue;
            if ("video".equals(style)) {
                boolean optedIn = Sessions.Y.equals(saved) || "both".equals(saved);
                edit.putString(id+"source",optedIn && !"vinyl".equals(owner) ? Sessions.Y : "");
            } else if (!Sessions.valid(saved) || (Sessions.Y.equals(saved) && "video".equals(owner))) {
                edit.remove(id+"source");
            }
        }
        edit.putBoolean("exclusiveYoutubeVideo",true).apply();
    }

    static String owner(Context context, int except, String source) {
        migrate(context);
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        for (Class<?> provider : Widget.TYPES) {
            for (int id : manager.getAppWidgetIds(new ComponentName(context,provider))) {
                String style = Widget.kind(context,id);
                if (id != except && !"entry".equals(style) && source.equals(Widget.prefs(context).getString(id+"source","")))
                    return style;
            }
        }
        return "";
    }

    static boolean available(Context context, int id, String style, String source) {
        if ("entry".equals(style)) return true;
        if (!Sessions.valid(source) || ("video".equals(style) && !Sessions.Y.equals(source))) return false;
        String existing = owner(context,id,source);
        return existing.isEmpty() || existing.equals(style);
    }

    static String name(String style) {
        return "vinyl".equals(style) ? "Glass Vinyl" : "Video Window";
    }
}

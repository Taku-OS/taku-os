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

    private static boolean supports(String style, String source) {
        return Sessions.valid(source) && (!"video".equals(style) || Sessions.Y.equals(source));
    }

    static boolean available(Context context, int id, String style, String source) {
        if ("entry".equals(style)) return true;
        return supports(style, source) && owner(context, id, source).isEmpty();
    }

    static final class Failure extends RuntimeException {
        final String code;
        Failure(String code, String message) { super(message); this.code = code; }
    }

    static synchronized String configure(Context context, int id, String requested) {
        if (!Widget.owns(context, id)) throw new Failure("NOT_FOUND", "Unknown music widget");
        String style = Widget.kind(context, id);
        if (!"vinyl".equals(style) && !"video".equals(style))
            throw new Failure("NOT_CONFIGURABLE", "Choose a Glass Vinyl or Video Window instance");
        String source;
        if (requested == null) {
            source = Widget.source(context, id);
            if (!Sessions.valid(source)) {
                source = Sessions.Y;
                if ("vinyl".equals(style) && available(context, id, style, Sessions.S)) {
                    boolean preferYouTube = context.getPackageManager().getLaunchIntentForPackage(Sessions.S) == null &&
                        context.getPackageManager().getLaunchIntentForPackage(Sessions.Y) != null && available(context, id, style, Sessions.Y);
                    if (!preferYouTube) source = Sessions.S;
                }
            }
        } else if ("spotify".equals(requested)) source = Sessions.S;
        else if ("youtube_music".equals(requested)) source = Sessions.Y;
        else throw new Failure("INVALID_ARGUMENT", "source must be spotify or youtube_music");
        save(context, id, style, source);
        return Sessions.S.equals(source) ? "spotify" : "youtube_music";
    }

    static synchronized void save(Context context, int id, String style, String source) {
        if (!Widget.owns(context, id)) throw new Failure("NOT_FOUND", "Unknown music widget");
        if (!"entry".equals(style)) {
            if (!supports(style, source))
                throw new Failure("UNSUPPORTED_SOURCE", "Video Window requires YouTube Music");
            String owner = owner(context, id, source);
            if (!owner.isEmpty()) throw new Failure("SOURCE_IN_USE", Sessions.name(source) + " is in use by " + name(owner));
        }
        if (!Widget.prefs(context).edit().putString(id + "kind", style).putString(id + "source", source).commit())
            throw new Failure("STATE_WRITE_FAILED", "Cannot save the widget binding");
    }

    static String name(String style) {
        return "vinyl".equals(style) ? "Glass Vinyl" : "Video Window";
    }
}

package org.taku.musicwidgets;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.RemoteViews;

public class Widget extends AppWidgetProvider {
    static final String PKG = "org.taku.musicwidgets";
    static final Class<?>[] TYPES = {Entry.class, Vinyl.class, Video.class};

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("instances", 0);
    }

    static boolean owns(Context c, int id) {
        AppWidgetProviderInfo info = AppWidgetManager.getInstance(c).getAppWidgetInfo(id);
        return info != null && PKG.equals(info.provider.getPackageName());
    }

    static String base(Context c, int id) {
        AppWidgetProviderInfo info = AppWidgetManager.getInstance(c).getAppWidgetInfo(id);
        String n = info == null ? "" : info.provider.getClassName();
        return n.endsWith(".Vinyl") ? "vinyl" : n.endsWith(".Video") ? "video" : "entry";
    }

    static String kind(Context c, int id) {
        return prefs(c).getString(id + "kind", base(c, id));
    }

    static String source(Context c, int id) {
        Bindings.migrate(c);
        return prefs(c).getString(id + "source", "");
    }

    static void refreshVideo(Context context, String key) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            VideoSource.Track current = VideoSource.current(Sessions.pick(context, Sessions.Y));
            if (current == null || !key.equals(current.key)) return;
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            for (Class<?> type : TYPES) {
                for (int id : manager.getAppWidgetIds(new ComponentName(context, type))) {
                    if ("video".equals(kind(context, id)) && Sessions.Y.equals(source(context, id))) one(context, id);
                }
            }
        });
    }

    static void all(Context c) {
        AppWidgetManager am = AppWidgetManager.getInstance(c);
        for (Class<?> t : TYPES) {
            for (int id : am.getAppWidgetIds(new ComponentName(c, t))) {
                one(c, id);
            }
        }
    }

    @Override
    public void onUpdate(Context c, AppWidgetManager a, int[] ids) {
        for (int id : ids) one(c, id);
    }

    @Override
    public void onAppWidgetOptionsChanged(Context c, AppWidgetManager a, int id, Bundle o) {
        one(c, id);
    }

    @Override
    public void onDeleted(Context c, int[] ids) {
        for (int id : ids) prefs(c).edit().remove(id + "kind").remove(id + "source").apply();
        all(c);
    }

    static PendingIntent pi(Context c, int id, String op, String pkg, boolean activity) {
        Intent i = new Intent(c, activity ? Setup.class : Keys.class)
            .setAction(PKG + "." + op)
            .setData(new Uri.Builder().scheme("taku-music").authority("widget")
                .appendPath("" + id).appendPath(op).appendPath(pkg).build())
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            .putExtra("op", op)
            .putExtra("src", pkg);
        int f = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        return activity ? PendingIntent.getActivity(c, 0, i, f) : PendingIntent.getBroadcast(c, 0, i, f);
    }

    static String field(MediaMetadata d, String k) {
        CharSequence t = d == null ? null : d.getText(k);
        return t == null ? "" : t.toString();
    }

    static long actions(MediaController m) {
        PlaybackState s = m == null ? null : m.getPlaybackState();
        return s == null ? 0 : s.getActions();
    }

    static boolean can(MediaController m, String op) {
        long a = actions(m);
        switch (op) {
            case "inlinePause":
                return (a & PlaybackState.ACTION_PAUSE) != 0 || (a & PlaybackState.ACTION_PLAY_PAUSE) != 0;
            case "back":
                return (a & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0;
            case "forward":
                return (a & PlaybackState.ACTION_SKIP_TO_NEXT) != 0;
            default:
                return (a & (PlaybackState.ACTION_PLAY_PAUSE
                    | (Sessions.playing(m) ? PlaybackState.ACTION_PAUSE : PlaybackState.ACTION_PLAY))) != 0;
        }
    }

    static PendingIntent pauseForVideo(Context c, int widgetId, String source, String descriptor) {
        Intent intent = new Intent(c, Keys.class)
            .setData(new Uri.Builder().scheme("taku-music").authority("inline")
                .appendPath(String.valueOf(widgetId))
                .appendPath(source)
                .appendPath(descriptor)
                .build())
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            .putExtra("op", "inlinePause")
            .putExtra("src", source)
            .putExtra("descriptor", descriptor);
        return PendingIntent.getBroadcast(c, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static void key(Context c, RemoteViews v, int id, int view, String op, MediaController m, String pkg) {
        boolean ok = can(m, op);
        v.setBoolean(view, "setEnabled", ok);
        v.setInt(view, "setImageAlpha", ok ? 255 : 75);
        v.setOnClickPendingIntent(view, pi(c, id, op, pkg, false));
    }

    static void one(Context c, int id) {
        if (!owns(c, id)) return;
        Sessions.ensureWatching(c);
        String kind = kind(c, id);
        String src = source(c, id);
        MediaController m = Sessions.pick(c, src);
        String pkg = m == null ? src : m.getPackageName();
        MediaMetadata d = m == null ? null : m.getMetadata();
        String title = VideoSource.extractTitle(d);
        String artist = VideoSource.extractArtist(d);

        boolean entry = "entry".equals(kind);
        boolean vid = "video".equals(kind);
        boolean on = Sessions.playing(m);
        RemoteViews v = new RemoteViews(PKG, entry ? R.layout.entry : vid ? R.layout.video : R.layout.vinyl);

        if (entry) {
            v.setTextViewText(R.id.song, "Now playing");
            v.setTextViewText(R.id.artist, src.isEmpty() ? "Connect your music" : title.isEmpty() ? "Choose a music source" : title);
            v.setOnClickPendingIntent(R.id.root, pi(c, id, "setup", src, true));
        } else {
            Bitmap cover = Artwork.cover(c, d);
            String empty = src.isEmpty() ? "Connect your music" : !Sessions.access(c) ? "Allow playback access" : "Nothing playing";
            if (vid) {
                String descriptor = VideoSource.widgetDescriptor(c, m);
                v.setTextViewText(R.id.inline_spec, descriptor);
                v.setOnClickPendingIntent(R.id.inline_pause, pauseForVideo(c, id, pkg, descriptor));
                v.setImageViewBitmap(R.id.picture, cover);
                v.setViewVisibility(R.id.empty, cover == null ? View.VISIBLE : View.GONE);
                v.setTextViewText(R.id.empty, title.isEmpty() ? empty : title);
            } else {
                int tint = Artwork.tone(cover);
                Bitmap disc = Artwork.disc(cover, tint);
                v.setImageViewBitmap(R.id.backdrop, Artwork.background(tint));
                for (int view : new int[]{R.id.still, R.id.disc1, R.id.disc2}) {
                    v.setImageViewBitmap(view, disc);
                }
                v.setViewVisibility(R.id.still, on ? View.GONE : View.VISIBLE);
                v.setViewVisibility(R.id.spin, on ? View.VISIBLE : View.GONE);
                v.setTextViewText(R.id.song, title.isEmpty() ? empty : title);
                v.setTextViewText(R.id.artist, title.isEmpty() ? (Sessions.valid(src) ? "Open " + Sessions.name(src) : "") : artist);
            }
            PendingIntent open = src.isEmpty() ? pi(c, id, "setup", "", true) : OpenPlayer.tap(c, id);
            String mediaDescription = vid
                ? (title.isEmpty() ? empty : "Album artwork for " + title + ". Open " + Sessions.name(pkg))
                : (src.isEmpty() ? "Connect your music" : "Open " + Sessions.name(pkg));
            v.setContentDescription(R.id.media, mediaDescription);
            v.setOnClickPendingIntent(R.id.media, open);
            v.setOnClickPendingIntent(R.id.root, open);
            key(c, v, id, R.id.back, "back", m, pkg);
            key(c, v, id, R.id.forward, "forward", m, pkg);
            String op = on ? "pause" : "play";
            key(c, v, id, R.id.toggle, op, m, pkg);
            v.setImageViewResource(R.id.toggle, on ? R.drawable.pause : R.drawable.music_play);
            v.setContentDescription(R.id.toggle, on ? "Pause" : "Play");
        }
        AppWidgetManager.getInstance(c).updateAppWidget(id, v);
    }
}

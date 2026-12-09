package org.taku.musicwidgets;

import android.Manifest;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class Sessions extends NotificationListenerService {
    static final String S = "com.spotify.music";
    static final String Y = "com.google.android.apps.youtube.music";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ArrayList<MediaController> WATCHED = new ArrayList<>();
    private static Context watchedApp;
    private static boolean listening;
    private static final Runnable UPDATE = () -> {
        if (watchedApp != null) Widget.all(watchedApp);
    };
    private static final MediaController.Callback CALLBACK = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata m) { schedule(); }
        @Override public void onPlaybackStateChanged(PlaybackState s) { schedule(); }
        @Override public void onSessionDestroyed() {
            MAIN.post(() -> {
                if (watchedApp != null) bind(controllers(watchedApp));
            });
        }
    };
    private static final MediaSessionManager.OnActiveSessionsChangedListener OBSERVER =
        list -> bind(filterValid(list));

    static boolean valid(String p) { return S.equals(p) || Y.equals(p); }

    static String name(String p) {
        return S.equals(p) ? "Spotify" : Y.equals(p) ? "YouTube Music" : "Music";
    }

    static ComponentName component(Context c) { return new ComponentName(c, Sessions.class); }

    static boolean hasMediaControl(Context c) {
        return c != null && c.checkSelfPermission(Manifest.permission.MEDIA_CONTENT_CONTROL)
            == PackageManager.PERMISSION_GRANTED;
    }

    static boolean listenerGranted(Context c) {
        if (c == null) return false;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        return nm != null && nm.isNotificationListenerAccessGranted(component(c));
    }

    static boolean access(Context c) {
        return hasMediaControl(c) || listenerGranted(c);
    }

    static List<MediaController> controllers(Context c) {
        if (c == null || !access(c)) return Collections.emptyList();
        MediaSessionManager m = c.getSystemService(MediaSessionManager.class);
        if (m == null) return Collections.emptyList();
        ComponentName preferred = listenerGranted(c) ? component(c) : null;
        try {
            return filterValid(m.getActiveSessions(preferred));
        } catch (SecurityException firstError) {
            ComponentName fallback = preferred != null && hasMediaControl(c) ? null
                : preferred == null && listenerGranted(c) ? component(c) : null;
            if (fallback != preferred) {
                try {
                    return filterValid(m.getActiveSessions(fallback));
                } catch (SecurityException ignored) {
                }
            }
            return Collections.emptyList();
        }
    }

    private static List<MediaController> filterValid(List<MediaController> list) {
        List<MediaController> out = new ArrayList<>();
        if (list != null) {
            for (MediaController m : list) {
                if (m != null && valid(m.getPackageName())) out.add(m);
            }
        }
        return out;
    }

    static boolean playing(MediaController m) {
        PlaybackState s = m == null ? null : m.getPlaybackState();
        return s != null && s.getState() == PlaybackState.STATE_PLAYING;
    }

    static MediaController pick(Context c, String source) {
        if (!valid(source) && !"both".equals(source)) return null;
        MediaController best = null;
        for (MediaController candidate : controllers(c)) {
            if (!"both".equals(source) && !source.equals(candidate.getPackageName())) continue;
            if (best == null || priority(candidate) > priority(best) ||
                (priority(candidate) == priority(best) && lastChange(candidate) > lastChange(best))) {
                best = candidate;
            }
        }
        return best;
    }

    private static int priority(MediaController m) {
        return playing(m) ? 2 : m.getMetadata() != null ? 1 : 0;
    }

    private static long lastChange(MediaController m) {
        PlaybackState p = m.getPlaybackState();
        return p == null ? 0 : p.getLastPositionUpdateTime();
    }

    static synchronized void ensureWatching(Context c) {
        startWatching(c, false);
    }

    private static synchronized void startWatching(Context c, boolean refreshNow) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        Context target = app != null ? app : c;
        if (!access(target)) return;
        watchedApp = target;
        if (listening) {
            if (refreshNow) bind(controllers(target));
            return;
        }
        MediaSessionManager m = target.getSystemService(MediaSessionManager.class);
        if (m == null) return;
        ComponentName preferred = listenerGranted(target) ? component(target) : null;
        try {
            m.addOnActiveSessionsChangedListener(OBSERVER, preferred, MAIN);
            listening = true;
            bind(controllers(target));
        } catch (SecurityException e) {
            if (preferred != null && hasMediaControl(target)) {
                try {
                    m.addOnActiveSessionsChangedListener(OBSERVER, null, MAIN);
                    listening = true;
                    bind(controllers(target));
                    return;
                } catch (SecurityException ignored) {
                }
            }
            schedule();
        }
    }

    private static synchronized void stopWatching(Context c) {
        if (c != null) {
            Context app = c.getApplicationContext();
            Context target = app != null ? app : c;
            if (access(target)) return;
        }
        if (listening && watchedApp != null) {
            MediaSessionManager m = watchedApp.getSystemService(MediaSessionManager.class);
            if (m != null) m.removeOnActiveSessionsChangedListener(OBSERVER);
            listening = false;
        }
        clear();
        MAIN.removeCallbacks(UPDATE);
    }

    private static void schedule() {
        MAIN.removeCallbacks(UPDATE);
        MAIN.postDelayed(UPDATE, 120);
    }

    private static synchronized void clear() {
        for (MediaController m : WATCHED) m.unregisterCallback(CALLBACK);
        WATCHED.clear();
    }

    private static synchronized void bind(List<MediaController> list) {
        clear();
        if (list != null) {
            for (MediaController m : list) {
                if (m != null && valid(m.getPackageName())) {
                    WATCHED.add(m);
                    m.registerCallback(CALLBACK, MAIN);
                }
            }
        }
        schedule();
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        startWatching(this, true);
    }

    @Override
    public void onListenerDisconnected() {
        stopWatching(this);
        Widget.all(this);
        super.onListenerDisconnected();
    }

    @Override
    public void onDestroy() {
        stopWatching(this);
        super.onDestroy();
    }
    // No notification callbacks, notification queries, analytics, network or persisted media history.
}

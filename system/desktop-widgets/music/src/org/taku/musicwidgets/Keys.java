package org.taku.musicwidgets;

import android.appwidget.AppWidgetManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.session.MediaController;

public final class Keys extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        int id = i.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1);
        if (!Widget.owns(c, id)) return;
        MediaController m = Sessions.pick(c, Widget.source(c, id));
        String op = i.getStringExtra("op");
        if (m == null || !m.getPackageName().equals(i.getStringExtra("src")) || op == null || !Widget.can(m, op)) return;
        if ("inlinePause".equals(op) && !VideoSource.descriptor(c, m).equals(i.getStringExtra("descriptor"))) return;
        MediaController.TransportControls t = m.getTransportControls();
        switch (op) {
            case "back":
                t.skipToPrevious();
                break;
            case "forward":
                t.skipToNext();
                break;
            case "play":
                if (!Sessions.playing(m)) t.play();
                break;
            case "inlinePause":
            case "pause":
                if (Sessions.playing(m)) t.pause();
                break;
        }
    }
}

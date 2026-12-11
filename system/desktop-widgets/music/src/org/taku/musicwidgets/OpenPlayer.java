package org.taku.musicwidgets;

import android.app.Activity;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;
import java.util.List;

/** Receives only a user tap from a widget, then opens the explicitly bound player. */
public final class OpenPlayer extends Activity {
    private boolean opened;

    static PendingIntent tap(Context context, int widgetId) {
        Intent intent = new Intent(context, OpenPlayer.class)
            .setData(Uri.parse("taku-music://widget/" + widgetId + "/play-current"))
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId);
        return PendingIntent.getActivity(context, widgetId, intent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || opened) return;
        opened = true;
        int id = getIntent().getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1);
        if (Widget.owns(this, id)) open(Widget.source(this, id));
        finish();
    }

    private void open(String source) {
        if ("both".equals(source)) {
            MediaController active = Sessions.pick(this, source);
            if (active == null) return;
            source = active.getPackageName();
        }
        if (!Sessions.valid(source)) return;
        MediaController session = Sessions.pick(this, source);
        MediaMetadata metadata = session == null ? null : session.getMetadata();
        Uri link = currentTrackLink(source, session, metadata);
        Intent track = link == null ? null : new Intent(Intent.ACTION_VIEW, link).setPackage(source);
        VideoMode.request(source);
        // A Spotify track link can navigate to its album. Keep the active queue and open
        // the full Now Playing view via the native mini-player instead.
        boolean hasTrack = !Sessions.S.equals(source) && startPlayer(track);
        if (!hasTrack && !startPlayer(getPackageManager().getLaunchIntentForPackage(source))) {
            Toast.makeText(this, "Open " + Sessions.name(source) + " after installing it.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (session != null && !Sessions.playing(session) && Widget.can(session, "play")) {
            PlaybackState state = session.getPlaybackState();
            if (state != null && metadata != null
                    && (state.getState() == PlaybackState.STATE_PAUSED || state.getState() == PlaybackState.STATE_STOPPED)) {
                session.getTransportControls().play();
            }
        }
        Log.i("TakuMusicOpen", Sessions.name(source) + (hasTrack ? " current track" : " app"));
    }

    private boolean startPlayer(Intent target) {
        if (target == null) return false;
        try {
            startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    static Uri currentTrackLink(String source, MediaController session, MediaMetadata metadata) {
        if (metadata == null || session == null || !source.equals(session.getPackageName())) return null;
        MediaDescription current = metadata.getDescription();
        Uri link = trackLink(source, current);
        PlaybackState state = session.getPlaybackState();
        if (link != null || state == null) return link;
        long activeId = state.getActiveQueueItemId();
        if (activeId == MediaSession.QueueItem.UNKNOWN_ID) return null;
        List<MediaSession.QueueItem> queue = session.getQueue();
        if (queue == null) return null;
        for (MediaSession.QueueItem item : queue) {
            if (item == null || item.getQueueId() != activeId) continue;
            MediaDescription description = item.getDescription();
            if (!sameQueueTitle(current.getTitle(), description.getTitle())) return null;
            if (!sameQueueSubtitle(current.getSubtitle(), description.getSubtitle())) return null;
            return trackLink(source, description);
        }
        return null;
    }

    private static boolean sameQueueTitle(CharSequence a, CharSequence b) {
        if (a == null || b == null) return false;
        if (TextUtils.equals(a, b)) return true;
        String na = VideoSource.normalizeTitle(a.toString());
        return !na.isEmpty() && na.equals(VideoSource.normalizeTitle(b.toString()));
    }

    private static boolean sameQueueSubtitle(CharSequence a, CharSequence b) {
        if (a == null || b == null) return true;
        if (TextUtils.equals(a, b)) return true;
        String na = VideoSource.normalizeArtist(a.toString());
        return !na.isEmpty() && na.equals(VideoSource.normalizeArtist(b.toString()));
    }

    private static Uri trackLink(String source, MediaDescription description) {
        if (description == null) return null;
        Uri uri = description.getMediaUri();
        String id = description.getMediaId();
        if (Sessions.Y.equals(source)) {
            String resolved = VideoSource.youtubeId(uri);
            if (resolved == null && id != null) {
                if (id.startsWith("https://")) resolved = VideoSource.youtubeId(Uri.parse(id));
                else if (VideoSource.isValidYoutubeId(id)) resolved = id;
            }
            return resolved != null ? Uri.parse("https://music.youtube.com/watch?v=" + resolved) : null;
        }
        for (String candidate : new String[] { uri == null ? "" : uri.toString(), id }) {
            if (candidate == null) continue;
            String spotifyId = VideoSource.spotifyId(Uri.parse(candidate));
            if (spotifyId != null) return Uri.parse("spotify:track:" + spotifyId);
        }
        return null;
    }
}

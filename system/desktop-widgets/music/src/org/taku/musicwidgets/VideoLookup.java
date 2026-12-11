package org.taku.musicwidgets;

import android.content.Context;
import java.util.LinkedHashMap;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/** One search at a time. Rapid track changes replace the waiting track, never queue a playlist. */
final class VideoLookup {
    interface Search { String find(String title, String artist) throws Exception; }

    interface Delay { void post(Runnable task, long delayMs); }

    private final Delay delay;
    private boolean wakeScheduled;
    private final Search search;
    private final Executor worker;
    private final LongSupplier clock;
    private final LinkedHashMap<String, Long> retryAfter = new LinkedHashMap<>();
    private String running;
    private VideoSource.Track waiting;
    static final long COOLDOWN_MS = 15 * 60_000L;

    VideoLookup(Search search, Executor worker, LongSupplier clock, Delay delay) {
        this.delay = delay;
        this.search = search;
        this.worker = worker;
        this.clock = clock;
    }

    synchronized void request(Context context, VideoSource.Track track) {
        long remaining = retryAfter.getOrDefault(track.searchKey, 0L) - clock.getAsLong();
        if (remaining > 0) {
            wakeAfter(context, remaining);
            return;
        }
        if (running != null) {
            waiting = running.equals(track.searchKey) ? null : track;
            return;
        }
        running = track.searchKey;
        worker.execute(() -> resolve(context, track));
    }

    private void wakeAfter(Context context, long delayMs) {
        if (wakeScheduled) return;
        wakeScheduled = true;
        delay.post(() -> {
            synchronized (this) { wakeScheduled = false; }
            if (!"video".equals(Bindings.owner(context, -1, Sessions.Y))) return;
            android.media.session.MediaController controller = Sessions.pick(context, Sessions.Y);
            VideoSource.Track active = VideoSource.current(controller);
            if (active != null && !active.artist.isEmpty() && VideoSource.UNAVAILABLE.equals(VideoSource.descriptor(context, controller)))
                request(context, active);
        }, delayMs);
    }

    private void resolve(Context context, VideoSource.Track track) {
        while (track != null) {
            String id = null;
            try {
                id = search.find(track.title, track.artist);
                if (VideoSource.isValidYoutubeId(id) && VideoSource.storeSearchResult(context, track, id))
                    Widget.refreshVideo(context, track.key);
            } catch (Exception unavailable) {
                android.util.Log.i("TakuMusicLookup", "Lookup deferred: " + unavailable.getClass().getSimpleName());
                id = null;
            }
            synchronized (this) {
                if (!VideoSource.isValidYoutubeId(id)) {
                    retryAfter.remove(track.searchKey);
                    retryAfter.put(track.searchKey, clock.getAsLong() + COOLDOWN_MS);
                    wakeAfter(context, COOLDOWN_MS);
                    if (retryAfter.size() > 64) retryAfter.remove(retryAfter.keySet().iterator().next());
                }
                track = waiting;
                waiting = null;
                running = track == null ? null : track.searchKey;
            }
        }
    }
}

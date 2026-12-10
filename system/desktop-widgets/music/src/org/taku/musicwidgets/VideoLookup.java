package org.taku.musicwidgets;

import android.content.Context;
import java.util.LinkedHashMap;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/** One search at a time. Rapid track changes replace the waiting track, never queue a playlist. */
final class VideoLookup {
    interface Search { String find(String title, String artist) throws Exception; }

    private final Search search;
    private final Executor worker;
    private final LongSupplier clock;
    private final LinkedHashMap<String, Long> retryAfter = new LinkedHashMap<>();
    private String running;
    private VideoSource.Track waiting;
    static final long COOLDOWN_MS = 15 * 60_000L;

    VideoLookup(Search search, Executor worker, LongSupplier clock) {
        this.search = search;
        this.worker = worker;
        this.clock = clock;
    }

    synchronized void request(Context context, VideoSource.Track track) {
        if (retryAfter.getOrDefault(track.searchKey, 0L) > clock.getAsLong()) return;
        if (running != null) {
            waiting = running.equals(track.searchKey) ? null : track;
            return;
        }
        running = track.searchKey;
        worker.execute(() -> resolve(context, track));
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
                    if (retryAfter.size() > 64) retryAfter.remove(retryAfter.keySet().iterator().next());
                }
                track = waiting;
                waiting = null;
                running = track == null ? null : track.searchKey;
            }
        }
    }
}

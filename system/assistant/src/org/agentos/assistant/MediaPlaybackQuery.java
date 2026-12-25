package org.agentos.assistant;

import android.content.ContentResolver;
import android.database.Cursor;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.MediaStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;

/** Bounded reads shared by the MediaStore audio and Recordings/ views. */
final class MediaPlaybackQuery {
    private static final ThreadPoolExecutor READERS = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), work -> {
                Thread thread = new Thread(work, "media-library-read");
                thread.setDaemon(true);
                return thread;
            });
    private static final Map<Integer, Integer> RUNNING = new HashMap<>();

    interface Read { JSONObject run(CancellationSignal cancel) throws Exception; }

    static JSONObject read(int uid, Read read) throws Exception {
        CancellationSignal signal = new CancellationSignal();
        synchronized (RUNNING) {
            if (RUNNING.getOrDefault(uid, 0) >= 2) throw new IllegalStateException("MEDIA_LIBRARY_BUSY");
            RUNNING.merge(uid, 1, Integer::sum);
        }
        Future<JSONObject> result;
        try {
            result = READERS.submit(() -> {
                try { return read.run(signal); }
                finally { release(uid); }
            });
        } catch (RejectedExecutionException busy) {
            release(uid);
            throw new IllegalStateException("MEDIA_LIBRARY_BUSY");
        }
        try {
            return result.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException | InterruptedException timeout) {
            // Only the worker releases its slot, even if the provider ignores cancellation.
            signal.cancel();
            if (timeout instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("MEDIA_LIBRARY_TIMEOUT");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception problem) throw problem;
            throw failed;
        }
    }

    private static void release(int uid) {
        synchronized (RUNNING) { RUNNING.computeIfPresent(uid, (key, count) -> count == 1 ? null : count - 1); }
    }

    private final ContentResolver resolver;
    private final CancellationSignal cancel;
    private final String unavailable;
    private final boolean includeTrashed;
    private final List<String> conditions = new ArrayList<>();
    private final List<String> values = new ArrayList<>();

    MediaPlaybackQuery(ContentResolver resolver, CancellationSignal cancel, boolean includeTrashed, String unavailable) {
        this.resolver = resolver;
        this.cancel = cancel;
        this.unavailable = unavailable;
        this.includeTrashed = includeTrashed;
        conditions.add("is_pending=0");
        if (!includeTrashed) conditions.add("is_trashed=0");
    }

    void equal(String column, Long value) {
        if (value == null) return;
        conditions.add(column + "=?");
        values.add(value.toString());
    }

    void recordings() {
        conditions.add("relative_path LIKE ?");
        values.add("Recordings/%");
    }

    void contains(String value, String... columns) {
        if (value.isEmpty()) return;
        String pattern = "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        List<String> terms = new ArrayList<>();
        for (String column : columns) {
            terms.add(column + " LIKE ? ESCAPE '!'");
            values.add(pattern);
        }
        conditions.add("(" + String.join(" OR ", terms) + ")");
    }

    int count() {
        // MediaProvider need not allow SQL aggregate expressions in the projection. Ask for
        // the cursor's count with just the ID column and never deserialize full audio rows.
        try (Cursor cursor = query(new String[]{"_id"}, null, 0, 0)) { return cursor.getCount(); }
    }

    Cursor query(String[] projection, String order, int limit, int offset) {
        Bundle args = new Bundle();
        args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, String.join(" AND ", conditions));
        if (!values.isEmpty()) args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, values.toArray(new String[0]));
        if (includeTrashed) args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        if (order != null) args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, order);
        if (limit > 0) {
            args.putInt(ContentResolver.QUERY_ARG_LIMIT, limit);
            args.putInt(ContentResolver.QUERY_ARG_OFFSET, offset);
        }
        Cursor cursor = resolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, args, cancel);
        if (cursor == null) throw new IllegalStateException(unavailable);
        return cursor;
    }
}

// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** One-shot, in-process picker result; no URI, reference image or content grant is persisted. */
final class WidgetReferenceRequest {
    interface Callback { void accept(MeetingLegacyRealtimeImage image, String error); }
    private static final long TTL_MS = 5 * 60_000L;
    private static final Map<String, Entry> pending = new LinkedHashMap<>();

    static synchronized String put(Callback callback) {
        if (callback == null) throw new IllegalArgumentException("missing_callback");
        expire();
        if (!pending.isEmpty()) throw new IllegalStateException("picker_busy");
        String id = UUID.randomUUID().toString();
        pending.put(id, new Entry(callback, SystemClock.elapsedRealtime() + TTL_MS));
        return id;
    }

    static synchronized boolean contains(String id) { expire(); return id != null && pending.containsKey(id); }
    static synchronized void cancel(String id) { if (id != null) pending.remove(id); }

    /** Must be delivered on Main. Ownership of the image moves to the callback. */
    static void deliver(String id, MeetingLegacyRealtimeImage image, String error) {
        final Entry entry;
        synchronized (WidgetReferenceRequest.class) { expire(); entry = pending.remove(id); }
        if (entry == null) { if (image != null) image.close(); return; }
        entry.callback.accept(image, error);
    }

    private static void expire() {
        long now = SystemClock.elapsedRealtime();
        ArrayList<Entry> expired = new ArrayList<>();
        Iterator<Entry> entries = pending.values().iterator();
        while (entries.hasNext()) {
            Entry entry = entries.next();
            if (entry.expiresAt <= now) { entries.remove(); expired.add(entry); }
        }
        for (Entry entry : expired) new Handler(Looper.getMainLooper()).post(() ->
                entry.callback.accept(null, "图片选择已超时，请重新选择。"));
    }

    private static final class Entry {
        final Callback callback;
        final long expiresAt;
        Entry(Callback callback, long expiresAt) { this.callback = callback; this.expiresAt = expiresAt; }
    }
}

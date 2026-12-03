// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.taku.tryon.data.BoundedImage;
import org.taku.tryon.importing.ImportMetadata;

/** A user-confirmed crop, held briefly in this process. Intents carry only its one-shot token. */
public final class ImportedRealtimeReference {
    public static final String EXTRA_REFERENCE_ID = "org.taku.tryon.extra.IMPORTED_REALTIME_REFERENCE_ID";
    static final long TTL_MS = 5 * 60_000L;
    private static final Slot<MeetingLegacyRealtimeImage> pending = new Slot<>();

    private ImportedRealtimeReference() {}

    /** Only the voice ticket consumer calls this; no external image URI or prompt enters this route. */
    static String prepareCosplayJpeg(byte[] jpeg) throws IOException {
        MeetingLegacyRealtimeImage image = null; String id = null;
        try {
            image = MeetingLegacyRealtimeImage.fromJpeg(jpeg);
            if (Thread.currentThread().isInterrupted()) throw new IOException("Look preparation was cancelled.");
            id = pending.put(image, SystemClock.elapsedRealtime()); image = null;
            final String token = id;
            if (!Cleanup.main.postDelayed(() -> discard(token), TTL_MS))
                throw new IOException("Could not hand over the captured look. Please ask Taku again.");
            return id;
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            if (id != null) discard(id);
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Could not prepare the captured look. Please ask Taku again.");
        } finally { if (image != null) image.close(); }
    }

    /** Borrows a user-captured bitmap; only the independent, bounded crop enters the handoff slot. */
    public static String prepareBitmap(Bitmap source, double[] region) throws IOException {
        if (source == null || source.isRecycled()) throw new IOException("截图已失效，请重新截取");
        Bitmap cropped = null;
        MeetingLegacyRealtimeImage image = null;
        String id = null;
        try {
            if (Thread.currentThread().isInterrupted()) throw new IOException("参考图准备已取消");
            int[] box = cropBounds(source.getWidth(), source.getHeight(), region);
            cropped = Bitmap.createBitmap(source, box[0], box[1], box[2] - box[0], box[3] - box[1]);
            image = MeetingLegacyRealtimeImage.fromBitmap(cropped);
            if (Thread.currentThread().isInterrupted()) throw new IOException("参考图准备已取消");
            id = pending.put(image, SystemClock.elapsedRealtime()); image = null;
            final String token = id;
            if (!Cleanup.main.postDelayed(() -> discard(token), TTL_MS)) throw new IOException("无法交接参考图，请重试");
            return id;
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            if (id != null) discard(id);
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("无法准备截图中的参考图，请缩小选区后重试");
        } finally {
            if (image != null) image.close();
            if (cropped != null && cropped != source) cropped.recycle();
        }
    }

    /** Prepares independent pixels without changing the saved photo draft or starting a model. */
    public static String prepare(Context context, BoundedImage source, double[] region) throws IOException {
        double[] box = ImportMetadata.validateRegion(region);
        if (source == null) throw new IOException("图片预览已失效，请重新分享");
        Bitmap oriented = null, cropped = null;
        MeetingLegacyRealtimeImage image = null;
        String id = null;
        try {
            if (Thread.currentThread().isInterrupted()) throw new IOException("图片准备已取消");
            oriented = source.decodeForImport(context);
            int[] crop = cropBounds(oriented.getWidth(), oriented.getHeight(), box);
            cropped = Bitmap.createBitmap(oriented, crop[0], crop[1], crop[2] - crop[0], crop[3] - crop[1]);
            image = MeetingLegacyRealtimeImage.fromBitmap(cropped);
            if (Thread.currentThread().isInterrupted()) throw new IOException("图片准备已取消");
            id = pending.put(image, SystemClock.elapsedRealtime());
            image = null; // The slot now owns the independent preview.
            final String token = id;
            if (!Cleanup.main.postDelayed(() -> discard(token), TTL_MS))
                throw new IOException("无法准备实时试穿，请返回后重试");
            return id;
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            if (id != null) discard(id);
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("无法准备这张参考图，请换一张较小的图片");
        } finally {
            if (image != null) image.close();
            if (cropped != null && cropped != oriented) cropped.recycle();
            if (oriented != null) oriented.recycle();
        }
    }

    /** Releases an unclaimed result after cancellation or a failed Activity launch. */
    public static void discard(String id) { pending.discard(id); }

    /** Returns null after expiry, process death or an earlier take. Ownership moves to the caller. */
    static MeetingLegacyRealtimeImage take(String id) { return pending.take(id, SystemClock.elapsedRealtime()); }

    // Keep crop arithmetic shared with the host regression; coordinates refer to EXIF-corrected pixels.
    static int[] cropBounds(int width, int height, double[] region) {
        if (width < 1 || height < 1) throw new IllegalArgumentException("invalid_image_dimensions");
        double[] box = ImportMetadata.validateRegion(region);
        int left = Math.min(width - 1, (int) Math.floor(box[0] * width));
        int top = Math.min(height - 1, (int) Math.floor(box[1] * height));
        int right = Math.max(left + 1, Math.min(width, (int) Math.ceil(box[2] * width)));
        int bottom = Math.max(top + 1, Math.min(height, (int) Math.ceil(box[3] * height)));
        return new int[]{left, top, right, bottom};
    }

    // Initialized only by Android preparation; host tests exercise the exact slot without a Looper.
    private static final class Cleanup {
        static final Handler main = new Handler(Looper.getMainLooper());
    }

    /** The same ownership rules apply to every resource, making expiry/eviction testable on the host. */
    static final class Slot<T extends AutoCloseable> {
        private final Map<String, Entry<T>> entries = new LinkedHashMap<>();

        synchronized String put(T value, long now) {
            if (value == null) throw new IllegalArgumentException("missing_reference");
            expire(now);
            while (entries.size() >= 2) {
                Iterator<Entry<T>> oldest = entries.values().iterator();
                Entry<T> removed = oldest.next(); oldest.remove(); release(removed.value);
            }
            String id = UUID.randomUUID().toString();
            entries.put(id, new Entry<>(value, now + TTL_MS));
            return id;
        }

        synchronized T take(String id, long now) {
            expire(now);
            Entry<T> entry = id == null ? null : entries.remove(id);
            return entry == null ? null : entry.value;
        }

        synchronized void discard(String id) {
            Entry<T> entry = id == null ? null : entries.remove(id);
            if (entry != null) release(entry.value);
        }

        private void expire(long now) {
            Iterator<Entry<T>> iterator = entries.values().iterator();
            while (iterator.hasNext()) {
                Entry<T> entry = iterator.next();
                if (entry.expiresAt <= now) { iterator.remove(); release(entry.value); }
            }
        }

        private static void release(AutoCloseable value) {
            try { value.close(); } catch (Exception ignored) { /* The entry is already removed. */ }
        }
    }

    private static final class Entry<T> {
        final T value;
        final long expiresAt;
        Entry(T value, long expiresAt) { this.value = value; this.expiresAt = expiresAt; }
    }
}

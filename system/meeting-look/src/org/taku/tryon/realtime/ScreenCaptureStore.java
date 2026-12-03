// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.UUID;
import org.taku.tryon.importing.ImportMetadata;

/** One pending, short-lived screenshot. Only an opaque ID may cross an Activity boundary. */
public final class ScreenCaptureStore {
    public static final String EXTRA_CAPTURE_ID = "org.taku.tryon.extra.MANUAL_SCREEN_CAPTURE_ID";
    private static final long TTL_MS = 2 * 60_000L;
    private static String token;
    private static Bitmap pending;
    private static String category;
    private static double[] region;
    private static long expiresAt;

    private ScreenCaptureStore() {}

    /** Takes ownership on success; a newer capture releases the previous unclaimed image. */
    static synchronized String put(Bitmap bitmap) {
        return putSelection(bitmap, "outfit", new double[]{0, 0, 1, 1});
    }

    /** Accepts a local model suggestion; the confirmation page remains the only camera entry point. */
    public static synchronized String putSelection(Bitmap bitmap, String selectedCategory, double[] selectedRegion) {
        if (bitmap == null || bitmap.isRecycled()) throw new IllegalArgumentException("missing_capture");
        if (!"outfit".equals(selectedCategory) && !"accessories".equals(selectedCategory))
            throw new IllegalArgumentException("invalid_category");
        double[] validRegion = ImportMetadata.validateRegion(selectedRegion);
        clear(); token = UUID.randomUUID().toString(); pending = bitmap;
        category = selectedCategory; region = validRegion;
        expiresAt = SystemClock.elapsedRealtime() + TTL_MS;
        String id = token;
        new Handler(Looper.getMainLooper()).postDelayed(() -> discard(id), TTL_MS);
        return id;
    }

    public static synchronized boolean contains(String id) {
        expire(); return id != null && id.equals(token) && pending != null;
    }

    /** Transfers the pixels exactly once. Process death or expiry returns null. */
    static synchronized Bitmap take(String id) {
        Selection selection = takeSelection(id);
        return selection == null ? null : selection.bitmap;
    }

    static synchronized Selection takeSelection(String id) {
        expire();
        if (id == null || !id.equals(token)) return null;
        Selection selection = new Selection(pending, category, region);
        pending = null; category = null; region = null; token = null; expiresAt = 0;
        return selection;
    }

    static final class Selection {
        final Bitmap bitmap;
        final String category;
        final double[] region;
        Selection(Bitmap bitmap, String category, double[] region) {
            this.bitmap = bitmap; this.category = category; this.region = region.clone();
        }
    }

    public static synchronized void discard(String id) { if (id != null && id.equals(token)) clear(); }
    static synchronized void clearPending() { clear(); }
    private static void expire() { if (pending != null && expiresAt <= SystemClock.elapsedRealtime()) clear(); }
    private static void clear() {
        if (pending != null && !pending.isRecycled()) pending.recycle();
        pending = null; category = null; region = null; token = null; expiresAt = 0;
    }
}

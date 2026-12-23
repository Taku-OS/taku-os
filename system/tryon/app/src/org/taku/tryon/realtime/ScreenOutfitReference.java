// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;

/**
 * One immutable, process-local image for the active outfit and a short explicit retry.
 * The private handle never resolves through a ContentProvider or touches the editor draft.
 */
final class ScreenOutfitReference {
    private static final String SCHEME = "taku-outfit";
    private static ScreenOutfitReference current;
    private final Uri handle = Uri.fromParts(SCHEME, UUID.randomUUID().toString(), null);
    private final long expires;
    private final byte[] image;
    private final String mode;

    private ScreenOutfitReference(byte[] image, long expires, String mode) {
        this.mode = mode;
        this.image = image.clone();
        this.expires = expires;
    }

    static boolean isScreen(Uri uri) { return SCHEME.equals(uri.getScheme()); }

    // Serialized with all other admissions under TryOnController.class.
    static synchronized Uri hold(byte[] jpeg, long expires, String mode) {
        if (current != null) discard(current.handle);
        ScreenOutfitReference next = new ScreenOutfitReference(jpeg, expires, mode);
        current = next;
        new Handler(Looper.getMainLooper()).postDelayed(() -> discard(next.handle),
                Math.max(0, expires - SystemClock.elapsedRealtime()));
        return next.handle;
    }

    static synchronized void discard(Uri handle) {
        if (current != null && current.handle.equals(handle)) {
            Arrays.fill(current.image, (byte) 0);
            current = null;
        }
    }

    // Only the app-private review activity can take ownership. A review never extends the deadline.
    record Selection(byte[] jpeg, long expires, String mode) { }

    static synchronized Selection takeForReview(Uri handle) {
        if (current == null || !current.handle.equals(handle)) return null;
        if (SystemClock.elapsedRealtime() >= current.expires) {
            discard(handle);
            return null;
        }
        Selection selected = new Selection(current.image, current.expires, current.mode);
        current = null;
        return selected;
    }

    static RealtimeImage read(Uri handle) throws IOException {
        byte[] copy;
        synchronized (ScreenOutfitReference.class) {
            if (current == null || !current.handle.equals(handle) || SystemClock.elapsedRealtime() >= current.expires)
                throw new IOException("reference_expired");
            copy = current.image.clone();
        }
        try { return RealtimeImage.fromJpeg(copy); }
        finally { Arrays.fill(copy, (byte) 0); }
    }
}

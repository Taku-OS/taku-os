// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.WindowManager;
import java.util.Arrays;

/** Private, single-use review. The bridge has no confirmed bytes until the user taps Try on. */
public final class ScreenOutfitReviewActivity extends DirectOutfitTryOnActivity {
    private static ScreenOutfitReviewActivity current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ScreenOutfitReference.Selection selection;
    private ScreenOutfitCard review;
    private Bitmap thumbnail;

    @Override void receive(Intent launch) {
        selection = ScreenOutfitFeedback.takeReview(launch.getStringExtra("reviewToken"));
        if (selection == null) { expired(); return; }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        // Home already bounded the JPEG to 1920 px per side. Only decode a thumbnail here.
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 4;
        byte[] bytes = selection.jpeg();
        thumbnail = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (thumbnail == null) { expired(); return; }
        current = this;
        review = ScreenOutfitCard.review(this, thumbnail, this::finish, this::confirm);
        card(review);
        main.postDelayed(this::expired, Math.max(0, selection.expires() - SystemClock.elapsedRealtime()));
        awaitCleanup();
    }

    private void awaitCleanup() {
        if (selection == null || isFinishing()) return;
        boolean busy = CallTryOnService.busy();
        review.setReady(!busy);
        if (busy) main.postDelayed(this::awaitCleanup, 250);
    }

    private void confirm() {
        if (isFinishing() || selection == null || !hasWindowFocus()) return;
        if (SystemClock.elapsedRealtime() >= selection.expires()) { expired(); return; }
        if (CallTryOnService.busy()) { awaitCleanup(); return; }
        mode = selection.mode();
        confirmed(selection.jpeg(), selection.expires());
        selection = null; // The bridge now owns and wipes these bytes, including on permission errors.
        bridge();
        clearReview();
        startConfirmed();
    }

    private void expired() {
        card(ScreenOutfitCard.expired(this, this::finish));
        clearReview();
    }

    static void dismissCurrent() {
        ScreenOutfitReviewActivity active = current;
        if (active != null) {
            active.finish();
            active.clearReview();
        }
    }

    private void clearReview() {
        if (current == this) current = null;
        main.removeCallbacksAndMessages(null);
        if (selection != null) Arrays.fill(selection.jpeg(), (byte) 0);
        selection = null;
        if (review != null) review.clearThumbnail();
        review = null;
        if (thumbnail != null) thumbnail.recycle();
        thumbnail = null;
    }

    @Override protected void onPause() {
        clearReview();
        super.onPause();
    }

    @Override protected void onDestroy() {
        clearReview();
        super.onDestroy();
    }
}

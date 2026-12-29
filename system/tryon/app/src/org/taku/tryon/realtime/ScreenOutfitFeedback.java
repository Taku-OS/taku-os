// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.widget.Toast;
import java.util.UUID;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuTheme;
import org.agentos.design.TakuToast;
import org.agentos.design.TakuToastTone;

/** Screen outfits never use the editor notification's one-tap paid retry. Main thread only. */
final class ScreenOutfitFeedback extends BroadcastReceiver {
    private static ScreenOutfitFeedback current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final WindowManager windows;
    private final Uri handle;
    private final long expires;
    private View shown;
    private String reviewToken;

    static boolean unlocked(Context context) {
        KeyguardManager lock = context.getSystemService(KeyguardManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        return lock != null && !lock.isKeyguardLocked() && power != null && power.isInteractive();
    }

    /** Called after Camera2 has closed. Never launch an activity without a tap on Review item. */
    static void finished(Context context, Uri handle, long expires, String state, String code) {
        TryOnResultWindow.dismissCurrent();
        boolean failed = "failed".equals(state);
        String message = switch (code) {
            case "session_limit" -> "Preview ended. Camera off.";
            case "user_stop" -> "Try-on stopped. Camera off.";
            default -> null;
        };
        if ((!failed && message == null) || !unlocked(context)) {
            ScreenOutfitReference.discard(handle);
            return;
        }
        if (!failed) ScreenOutfitReference.discard(handle);
        try {
            Display display = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            Context visual = context.getApplicationContext().createWindowContext(display, LayoutParams.TYPE_APPLICATION_OVERLAY, null);
            ScreenOutfitFeedback feedback = new ScreenOutfitFeedback(visual, handle, expires);
            visual.registerReceiver(feedback, new IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED);
            current = feedback;
            if (failed) feedback.failure();
            else feedback.toast(message);
        } catch (RuntimeException unavailable) {
            // Overlay permission may have been revoked during the session.
            dismissCurrent();
            ScreenOutfitReference.discard(handle);
            Toast.makeText(context, failed ? "Preview stopped. Open the photo and ask me to try it on again." : message,
                    Toast.LENGTH_LONG).show();
        }
    }

    private ScreenOutfitFeedback(Context context, Uri handle, long expires) {
        this.context = context;
        this.windows = context.getSystemService(WindowManager.class);
        this.handle = handle;
        this.expires = expires;
    }

    private void toast(String message) {
        LayoutParams layout = overlay();
        layout.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        layout.y = TakuTheme.dpInt(context, TakuSpace.SCREEN);
        layout.flags |= LayoutParams.FLAG_NOT_TOUCHABLE;
        shown = TakuToast.view(context, TakuToastTone.SUCCESS, message, TakuTheme.colors(context));
        windows.addView(shown, layout);
        main.postDelayed(this::dismiss, 3000);
    }

    private void failure() {
        long remaining = expires - SystemClock.elapsedRealtime();
        if (remaining <= 0) { expired(); return; }
        card(ScreenOutfitCard.message(context, "Your preview stopped.",
                "The camera is off. Review your selection to try again. A new session may cost extra.",
                "Close", this::dismiss, "Review item", this::review));
        main.postDelayed(this::expired, remaining);
    }

    private void expired() {
        if (current != this) return;
        main.removeCallbacksAndMessages(null);
        ScreenOutfitReference.discard(handle);
        if (!unlocked(context)) { dismiss(); return; }
        try {
            card(ScreenOutfitCard.expired(context, this::dismiss));
            main.postDelayed(this::dismiss, 12_000);
        } catch (RuntimeException unavailable) { dismiss(); }
    }

    private void card(View view) {
        if (shown != null) windows.removeViewImmediate(shown);
        shown = view;
        LayoutParams layout = overlay();
        placeCard(context, layout);
        // A non-focusable overlay cannot take the status row from the foreground app.
        layout.setFitInsetsTypes(WindowInsets.Type.statusBars());
        windows.addView(shown, layout);
    }

    static void placeCard(Context context, LayoutParams layout) {
        int inset = TakuTheme.dpInt(context, TakuSpace.SMALL);
        int width = context.getSystemService(WindowManager.class).getCurrentWindowMetrics().getBounds().width();
        layout.width = Math.min(TakuTheme.dpInt(context, 396), Math.max(1, width - 2 * inset));
        layout.height = LayoutParams.WRAP_CONTENT;
        layout.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        layout.y = inset;
        layout.flags |= LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        layout.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        layout.setFitInsetsTypes(0);
    }

    private static LayoutParams overlay() {
        return new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, LayoutParams.TYPE_APPLICATION_OVERLAY,
                LayoutParams.FLAG_NOT_FOCUSABLE | LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT);
    }

    private void review() {
        if (current != this || reviewToken != null) return;
        if (!unlocked(context)) { dismiss(); return; }
        if (SystemClock.elapsedRealtime() >= expires) { expired(); return; }
        reviewToken = UUID.randomUUID().toString();
        try {
            context.startActivity(new Intent(context, ScreenOutfitReviewActivity.class)
                    .putExtra("reviewToken", reviewToken)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        } catch (RuntimeException unavailable) { expired(); }
    }

    static ScreenOutfitReference.Selection takeReview(String token) {
        ScreenOutfitFeedback card = current;
        if (card == null || token == null || !token.equals(card.reviewToken)) return null;
        ScreenOutfitReference.Selection selection = unlocked(card.context)
                ? ScreenOutfitReference.takeForReview(card.handle) : null;
        card.dismiss();
        return selection;
    }

    static void dismissCurrent() {
        if (current != null) current.dismiss();
        ScreenOutfitReviewActivity.dismissCurrent();
    }

    private void dismiss() {
        if (current != this) return;
        current = null;
        main.removeCallbacksAndMessages(null);
        ScreenOutfitReference.discard(handle);
        context.unregisterReceiver(this);
        if (shown != null) {
            try { windows.removeViewImmediate(shown); }
            catch (IllegalArgumentException alreadyRemoved) { /* Overlay permission was revoked. */ }
        }
    }

    @Override public void onReceive(Context context, Intent intent) { dismiss(); }
}

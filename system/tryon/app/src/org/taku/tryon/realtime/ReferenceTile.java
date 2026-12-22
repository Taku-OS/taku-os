// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.agentos.design.*;
import org.taku.tryon.ui.Ui;

/** Show the entire outfit, using the same size limits, orientation and validation as the call. */
final class ReferenceTile extends FrameLayout {
    private final ImageView photo;
    private final LinearLayout placeholder;
    private final TextView title, note;
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable changed;
    private final Runnable timeout = this::timedOut;
    private void timedOut() {
        cancelLoad();
        unavailable("The image took too long to load.");
        changed.run();
    }
    private ReferenceRead reading;
    private long displayedGeneration = -1;

    ReferenceTile(Context context, Ui ui, Runnable choose, Runnable changed) {
        super(context);
        this.changed = changed;
        setBackground(TakuShapes.fill(context, ui.colors.backgroundsPrimary,
                TakuRadius.COMPACT_CARDS, ui.colors.separatorsDefault, 1));
        setClipToOutline(true);
        setFocusable(true);
        setOnClickListener(v -> choose.run());
        photo = new ImageView(context);
        photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        addView(photo, new LayoutParams(-1, -1));

        placeholder = ui.column();
        placeholder.setGravity(Gravity.CENTER);
        placeholder.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        placeholder.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        ImageView icon = new ImageView(context);
        icon.setBackground(TakuShapes.fill(context, ui.colors.fillsControlBackground, TakuRadius.FULL));
        TakuIcons.apply(icon, TakuIcon.PHOTOS, ui.colors.iconsPrimary, 24);
        placeholder.addView(icon, new LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)));
        title = ui.text("", TakuText.LABEL_16_TALL, ui.colors.labelsPrimary);
        note = ui.text("", TakuText.BODY_14, ui.colors.labelsTertiary);
        title.setGravity(Gravity.CENTER);
        note.setGravity(Gravity.CENTER);
        ui.add(placeholder, title, 12);
        ui.add(placeholder, note, 4);
        addView(placeholder, new LayoutParams(-1, -1));
    }

    boolean ready(long generation) { return displayedGeneration == generation; }
    boolean loading() { return reading != null; }

    private void hint(String label, String description) {
        displayedGeneration = -1;
        photo.setImageDrawable(null);
        placeholder.setVisibility(VISIBLE);
        title.setText(label);
        note.setText(description);
        setContentDescription(label + ". " + description);
    }

    private void unavailable(String reason) {
        hint("Choose another image", reason);
    }

    void load(String uri, long generation, boolean character, boolean expired) {
        cancelLoad();
        if (expired) {
            unavailable("The previous reference expired.");
        } else if (uri.isEmpty()) {
            hint("Choose reference image", character ? "Pick a clear photo of the character." : "Pick a clear photo of the outfit.");
        } else {
            hint("Preparing image…", "Tap to choose a different photo.");
            ReferenceRead request = new ReferenceRead();
            reading = request;
            main.postDelayed(timeout, 15000);
            Context app = getContext().getApplicationContext();
            decoder.execute(() -> {
                Bitmap result = null;
                try (request; RealtimeImage image = request.read(app, Uri.parse(uri))) {
                    result = image.preview.copy(Bitmap.Config.ARGB_8888, false);
                } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
                    // Expired document grants and unsupported inputs are recoverable via the picker.
                }
                Bitmap bitmap = result;
                main.post(() -> {
                    if (request != reading) return;
                    main.removeCallbacks(timeout);
                    reading = null;
                    if (bitmap == null) {
                        unavailable("Use a JPG, PNG or WebP up to 8 MB and 32 MP.");
                    } else {
                        photo.setImageBitmap(bitmap);
                        placeholder.setVisibility(GONE);
                        setContentDescription("Change reference image");
                        displayedGeneration = generation;
                    }
                    changed.run();
                });
            });
        }
    }

    private void cancelLoad() {
        main.removeCallbacks(timeout);
        ReferenceRead previous = reading;
        reading = null;
        // Cancelling a remote document provider can itself block on binder.
        if (previous != null) new Thread(previous::close, "tryon-cancel-image").start();
    }

    void release() {
        cancelLoad();
        decoder.shutdownNow();
        photo.setImageDrawable(null);
    }
}

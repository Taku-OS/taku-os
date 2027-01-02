// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.function.Consumer;
import org.taku.tryon.contract.OutfitContract;

/** A generated proposal belongs only to the visible meeting editor. Never writes to a gallery or draft. */
final class MeetingSuggestion implements AutoCloseable {
    private final Activity page;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refresh;
    private final Consumer<String> failed;
    private MeetingLookGarmentImageClient job;
    private MeetingLookGarmentImageClient.Result result;
    private long deadline;
    private int variation;

    MeetingSuggestion(Activity page, Runnable refresh, Consumer<String> failed) {
        this.page = page;
        this.refresh = refresh;
        this.failed = failed;
    }

    boolean loading() { return job != null; }
    Bitmap image() { return result == null ? null : result.image.preview; }
    long deadline() { return deadline; }
    byte[] confirmedImage() {
        if (result == null || SystemClock.elapsedRealtime() >= deadline) return null;
        return result.jpeg;
    }

    static boolean canGenerate(Activity page) {
        RealtimeCallConfiguration config = TryOnController.configuration(page, TryOnController.MEETING);
        return config.canPrepareReference(page, false);
    }

    // The caller displays the billing disclosure and checks foreground focus before the tap.
    void generate(String brief) {
        if (job != null || result != null || !page.hasWindowFocus()) return;
        String description = brief.isBlank() ? "Professional clothing for a video call" : brief;
        String preference = switch (variation++ % 3) {
            case 0 -> "Use a polished, understated look.";
            case 1 -> "Suggest a different, relaxed but professional combination.";
            default -> "Try another color palette and a different silhouette.";
        };
        RealtimeCallConfiguration config = TryOnController.configuration(page, TryOnController.MEETING);
        boolean preferDevkit = config.effectiveSource(page) == RealtimeCallConfiguration.Source.TAKU;
        MeetingLookGarmentImageClient request = new MeetingLookGarmentImageClient(page);
        job = request;
        refresh.run();
        new Thread(() -> {
            try {
                var ready = preferDevkit
                        ? request.generateViaDevkit(page, "Meeting look", description + " " + preference)
                        : request.generate("Meeting look", description + " " + preference);
                main.post(() -> {
                    if (job != request || page.isFinishing() || page.isDestroyed()) { ready.close(); return; }
                    job = null;
                    result = ready;
                    deadline = SystemClock.elapsedRealtime() + OutfitContract.CONFIRMATION_TTL_MS;
                    main.postDelayed(() -> {
                        if (result == ready) { close(); refresh.run(); }
                    }, OutfitContract.CONFIRMATION_TTL_MS);
                    refresh.run();
                });
            } catch (MeetingLookGarmentImageClient.Failure error) {
                String msg = failureMessage(error.code, preferDevkit);
                main.post(() -> {
                    if (job != request) return;
                    job = null;
                    refresh.run();
                    failed.accept(msg);
                });
            } catch (Exception | OutOfMemoryError error) {
                String msg = failureMessage("garment_network_failed", preferDevkit);
                main.post(() -> {
                    if (job != request) return;
                    job = null;
                    refresh.run();
                    failed.accept(msg);
                });
            }
        }, "tryon-garment").start();
    }

    private static String failureMessage(String code, boolean devkit) {
        if (code != null && code.startsWith("taku_")) {
            return CallTryOnFailures.cloud(code);
        }
        return devkit
                ? "Couldn’t generate a look. Check your Taku account and connection."
                : "Couldn’t generate a look. Check your fal key and connection.";
    }

    void cancelPending() {
        var pending = job;
        job = null;
        if (pending != null) pending.cancel();
    }

    @Override public void close() {
        cancelPending();
        if (result != null) result.close();
        result = null;
        deadline = 0;
    }
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.*;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.agentos.recording.RecordingService.RUN;

/** Intent contents and permission callbacks never authorize the microphone. */
public final class RecordingActivity extends Activity {
    private final ExecutorService files = Executors.newSingleThreadExecutor();
    private Run.State shown;
    private LinearLayout body;
    private AlertDialog dialog;
    private boolean resumed;
    private int revision;
    private boolean confirmOnResume;
    static final String REQUEST = "org.agentos.recording.REQUEST_CONFIRMATION";

    private final Runnable update = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            if (shown != RUN.state()) render();
            body.postDelayed(this, 300);
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        confirmOnResume = saved == null && REQUEST.equals(getIntent().getAction());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        ScrollView scroll = new ScrollView(this);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout());
            view.setPadding(pad + bars.left, bars.top + pad, pad + bars.right, bars.bottom + pad);
            return insets;
        });
        scroll.addView(body);
        setContentView(scroll);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        confirmOnResume = REQUEST.equals(intent.getAction());
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        shown = null;
        update.run();
        if (confirmOnResume) {
            confirmOnResume = false;
            // An external request can show the same dialog, never simulate the positive click.
            if (!RUN.busy() && RecordingService.unlocked(this)) askForConsent();
        }
    }

    @Override protected void onPause() {
        resumed = false;
        revision++;
        body.removeCallbacks(update);
        if (dialog != null) dialog.dismiss();
        body.removeAllViews();
        super.onPause();
    }

    @Override protected void onDestroy() {
        files.shutdown();
        super.onDestroy();
    }

    private void text(int string, int size) {
        TextView label = new TextView(this);
        label.setText(string);
        label.setTextSize(size);
        label.setPadding(0, 12, 0, 24);
        body.addView(label);
    }

    private void button(CharSequence title, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setFilterTouchesWhenObscured(true);
        button.setOnClickListener(v -> action.run());
        body.addView(button);
    }

    private void confirm(String message, int positive, Runnable action) {
        if (!resumed || !RecordingService.unlocked(this)) return;
        dialog = new AlertDialog.Builder(this).setMessage(message)
                .setPositiveButton(positive, null).setNegativeButton(android.R.string.cancel, null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        Button yes = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        yes.setFilterTouchesWhenObscured(true);
        yes.setOnClickListener(v -> {
            if (resumed && v.hasWindowFocus() && RecordingService.unlocked(this)) action.run();
            dialog.dismiss();
        });
    }

    private void request() {
        if (!RecordingService.granted(this)) {
            requestPermissions(RecordingService.PERMISSIONS, 1);
            return;
        }
        askForConsent();
    }

    private void askForConsent() {
        confirm(getString(R.string.consent) + "\n\n" + getString(R.string.notice), R.string.confirm, () -> {
            if (!RecordingService.granted(this)) {
                // A permission result is never reused as recording consent.
                requestPermissions(RecordingService.PERMISSIONS, 1);
                return;
            }
            int id = RUN.confirm(resumed, true);
            if (id == 0) return;
            try {
                startForegroundService(new Intent(this, RecordingService.class).setIdentifier(Integer.toString(id)));
            } catch (RuntimeException unavailable) {
                RUN.end(Run.End.GAP);
            }
            render();
        });
    }

    private void render() {
        int version = ++revision;
        body.removeAllViews();
        shown = RUN.state();
        int status = switch (shown) {
            case OFF -> R.string.off;
            case STARTING -> R.string.starting;
            case RECORDING -> R.string.recording;
            case MISSING -> R.string.missing;
            case STOPPING -> R.string.stopping;
            case PAUSED -> R.string.paused;
            case INTERRUPTED -> R.string.gap;
            case START_FAILED -> R.string.start_failed;
            case WAKE_BUSY -> R.string.wake_busy;
            case NO_INPUT -> R.string.no_input;
        };
        text(status, 24);
        if (RUN.busy() || shown == Run.State.PAUSED) {
            button(getString(R.string.stop), () -> RecordingService.stopCapture(Run.End.STOP));
        }
        if (RUN.busy()) {
            if (shown == Run.State.RECORDING) button(getString(R.string.pause), () -> RecordingService.stopCapture(Run.End.PAUSE));
            return;
        }
        text(R.string.notice, 16);
        text(R.string.requirements, 15);
        button(getString(shown == Run.State.PAUSED ? R.string.resume : R.string.start), this::request);
        text(R.string.history, 20);
        if (!RecordingService.unlocked(this)) return;
        files.execute(() -> {
            try {
                List<Clips.Entry> entries = RecordingService.clips(this).history();
                runOnUiThread(() -> {
                    if (version != revision || !resumed || !RecordingService.unlocked(this)) return;
                    if (entries.isEmpty()) text(R.string.empty, 16);
                    DateFormat format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM);
                    for (Clips.Entry entry : entries) {
                        String time = format.format(new Date(entry.millis()));
                        String label = getString(R.string.clip, time, entry.durationMs());
                        if (entry.gapBeforeMs() > 0) label = getString(R.string.gap_before, entry.gapBeforeMs()) + label;
                        if (entry.gapAfterMs() > 0) label += getString(R.string.gap_after, entry.gapAfterMs());
                        button(getString(R.string.remove) + " · " + label, () ->
                                confirm(getString(R.string.delete_clip, time), R.string.remove, () -> delete(entry)));
                    }
                });
            } catch (Exception unavailable) {
                runOnUiThread(() -> { if (version == revision) text(R.string.failed, 16); });
            }
        });
    }

    private void delete(Clips.Entry entry) {
        files.execute(() -> {
            try {
                if (RUN.busy() || !RecordingService.unlocked(this)) return;
                RecordingService.clips(this).delete(entry.id());
                runOnUiThread(() -> { if (resumed) render(); });
            } catch (Exception unavailable) {
                runOnUiThread(() -> {
                    if (resumed) Toast.makeText(this, R.string.delete_failed, Toast.LENGTH_LONG).show();
                });
            }
        });
    }
}

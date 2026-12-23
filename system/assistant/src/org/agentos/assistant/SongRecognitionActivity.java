// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import org.agentos.design.TakuBlur;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuTheme;
import org.agentos.design.TakuWindows;

/** A visible, one-shot confirmation, even for a fully trusted caller. No background recording. */
public final class SongRecognitionActivity extends Activity {
    private static final int MIC = 1, PICK = 2;
    private final Runnable close = this::finish;
    private SongRecognition job;
    private SongRecognitionCard card;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean started;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        job = SongRecognition.attach(this, getIntent().getStringExtra("requestId"), close, this::renderPhase);
        if (job == null) { finish(); return; }
        setTitle(R.string.song_title);
        setFinishOnTouchOutside(false);
        TakuWindows.scrim(getWindow(), TakuBlur.SM);
        FrameLayout overlay = new FrameLayout(this);
        int margin = TakuTheme.dpInt(this, TakuSpace.STANDARD);
        overlay.setOnApplyWindowInsetsListener((v, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left + margin, bars.top + margin, bars.right + margin, bars.bottom + margin);
            return insets;
        });
        card = new SongRecognitionCard(this, job, this::confirm, this::cancel);
        overlay.addView(card, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        setContentView(overlay);
    }

    private void confirm() {
        if (job.ambient && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (job.waitForInput()) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC);
        } else if (!job.ambient && job.attachment == null) {
            if (!job.waitForInput()) return;
            try {
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*")
                        .putExtra(Intent.EXTRA_LOCAL_ONLY, true), PICK);
            } catch (RuntimeException unavailable) {
                job.fail("open", "SONG_PICKER_UNAVAILABLE");
            }
        } else {
            job.approve(null);
            begin();
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code != MIC || job == null) return;
        if (grants.length != 1 || grants[0] != PackageManager.PERMISSION_GRANTED) {
            job.fail("foreground", "SONG_MIC_PERMISSION_REQUIRED");
            return;
        }
        job.approve(null);
        begin();
    }

    @Override protected void onActivityResult(int code, int status, Intent data) {
        super.onActivityResult(code, status, data);
        if (code != PICK || job == null) return;
        if (status != RESULT_OK || data == null || data.getData() == null) { cancel(); return; }
        job.approve(data.getData());
        begin();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) begin();
    }

    private void begin() {
        if (job == null || !hasWindowFocus() || isFinishing() || isDestroyed()) return;
        job.begin(getApplicationContext());
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        renderPhase();
    }

    private void renderPhase() {
        main.removeCallbacks(tick);
        if (!started || card == null || isFinishing() || isDestroyed()) return;
        SongRecognition.Phase phase = job.phase();
        card.show(phase);
        if (phase == SongRecognition.Phase.ACQUIRING_AUDIO && job.ambient) tick.run();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!started || isFinishing() || job.phase() != SongRecognition.Phase.ACQUIRING_AUDIO) return;
            card.updateCapture(SongMicCaptureService.capturedFraction());
            main.postDelayed(this, 100);
        }
    };

    private void cancel() {
        job.fail("request", "SONG_CANCELLED");
        finish();
    }

    @Override protected void onStop() {
        started = false;
        main.removeCallbacks(tick);
        if (job != null && !isChangingConfigurations()) job.uiStopped(close);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (job != null) job.detach(close, isChangingConfigurations());
        super.onDestroy();
    }
}

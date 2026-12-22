// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A visible, one-shot confirmation, even for a fully trusted caller. No background recording. */
public final class SongRecognitionActivity extends Activity {
    private static final int MIC = 1, PICK = 2;
    private final Runnable close = this::finish;
    private SongRecognition job;
    private TextView message;
    private Button accept;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        job = SongRecognition.attach(this, getIntent().getStringExtra("requestId"), close, this::renderPhase);
        if (job == null) { finish(); return; }
        setTitle(R.string.song_title);
        setFinishOnTouchOutside(false);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, pad, pad, pad / 2);
        message = new TextView(this);
        message.setTextSize(16);
        message.setPadding(0, 0, 0, pad);
        int prompt = job.ambient ? R.string.song_ambient :
                job.attachment == null ? R.string.song_file : R.string.song_attachment;
        String question = job.attachment == null ? getString(prompt, job.seconds)
                : getString(prompt, job.seconds, job.attachment.name(), job.attachment.size());
        message.setText(question + "\n\n" + getString(R.string.song_disclosure));
        content.addView(message);
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.END);
        Button cancel = new Button(this);
        cancel.setText(android.R.string.cancel);
        cancel.setOnClickListener(v -> cancel());
        actions.addView(cancel);
        accept = new Button(this);
        accept.setText(job.ambient ? R.string.song_listen :
                job.attachment == null ? R.string.song_pick : R.string.song_match);
        accept.setFilterTouchesWhenObscured(true);
        accept.setOnClickListener(v -> {
            v.setVisibility(View.GONE);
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
        });
        actions.addView(accept);
        content.addView(actions);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
        renderPhase();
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

    private void renderPhase() {
        if (accept == null || isFinishing() || isDestroyed()) return;
        SongRecognition.Phase phase = job.phase();
        accept.setVisibility(phase == SongRecognition.Phase.CONSENT ? View.VISIBLE : View.GONE);
        switch (phase) {
            case CHECKING -> message.setText(R.string.song_checking);
            case ACQUIRING_AUDIO -> message.setText(job.ambient
                    ? getString(R.string.song_listening, job.seconds) : getString(R.string.song_identifying));
            case LOOKUP -> message.setText(R.string.song_identifying);
            default -> { }
        }
    }

    private void cancel() {
        job.fail("request", "SONG_CANCELLED");
        finish();
    }

    @Override protected void onStop() {
        if (job != null && !isChangingConfigurations()) job.uiStopped(close);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (job != null) job.detach(close, isChangingConfigurations());
        super.onDestroy();
    }
}

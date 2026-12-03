// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.TextView;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Separate, short-lived picker task. Finishing returns to the existing conference task. */
public final class WidgetReferenceActivity extends Activity {
    private static final int PICK = 7341;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService images = Executors.newSingleThreadExecutor();
    private String requestId;
    private boolean destroyed, delivered;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        requestId = getIntent().getStringExtra("requestId");
        if (!WidgetReferenceRequest.contains(requestId)) { finishAndRemoveTask(); return; }
        TextView message = new TextView(this);
        message.setText("正在准备服装参考图…"); message.setTextSize(17);
        message.setTextColor(Color.rgb(29, 29, 28)); message.setBackgroundColor(Color.rgb(250, 248, 245));
        message.setGravity(Gravity.CENTER); setContentView(message);
        if (state == null) {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/jpeg", "image/png", "image/webp"})
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try { startActivityForResult(picker, PICK); }
            catch (RuntimeException failure) { complete(null, "无法打开系统图片选择器，请稍后重试。"); }
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK) return;
        if (result != RESULT_OK || data == null || data.getData() == null) { complete(null, null); return; }
        final android.net.Uri uri = data.getData();
        images.execute(() -> {
            MeetingLegacyRealtimeImage image = null;
            String error = null;
            try { image = MeetingLegacyRealtimeImage.read(getApplicationContext(), uri); }
            catch (IOException | RuntimeException | OutOfMemoryError failure) {
                error = failure instanceof MeetingLegacyRealtimeImage.Failure ? failure.getMessage() : "无法准备这张参考图，请换一张较小的图片。";
            }
            MeetingLegacyRealtimeImage ready = image;
            String problem = error;
            main.post(() -> {
                if (destroyed) { if (ready != null) ready.close(); return; }
                complete(ready, problem);
            });
        });
    }

    private void complete(MeetingLegacyRealtimeImage image, String error) {
        if (delivered) { if (image != null) image.close(); return; }
        delivered = true;
        WidgetReferenceRequest.deliver(requestId, image, error);
        finishAndRemoveTask();
    }

    @Override protected void onDestroy() {
        destroyed = true; images.shutdownNow();
        if (!isChangingConfigurations() && !delivered)
            WidgetReferenceRequest.deliver(requestId, null, "图片选择已结束，可以重新选择。");
        super.onDestroy();
    }
}

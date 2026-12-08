// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware.probe;

import android.app.Activity;
import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Messenger;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Emulator acceptance helper. `--es action attach`: stands in for Live Talk, attaching an ImageReader
 * surface as a camera consumer and logging frames it receives. `--es action call --es method M`: calls the
 * provider as this app (signed with a third-party key, it must be refused). Results go to logcat tag
 * TakuHardwareProbe.
 */
public final class ProbeActivity extends Activity {
    static final String TAG = "TakuHardwareProbe";
    static final Uri HARDWARE = Uri.parse("content://org.agentos.hardware.open-access");
    private static final Binder TOKEN = new Binder();
    private static ImageReader reader;
    private static final AtomicLong frames = new AtomicLong();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String action = getIntent().getStringExtra("action");
        new Thread(() -> {
            try {
                if ("attach".equals(action)) attach();
                else if ("call".equals(action)) call(getIntent().getStringExtra("method"), getIntent().getStringExtra("arg"));
            } catch (Exception error) {
                Log.e(TAG, "probe failed", error);
            }
        }).start();
        moveTaskToBack(true);
    }

    private void call(String method, String arg) {
        try {
            Bundle out = getContentResolver().call(HARDWARE, method, arg == null ? "{}" : arg, null);
            Log.i(TAG, "call " + method + " -> " + (out == null ? "null" : out.getString("result")));
        } catch (Exception error) {
            Log.i(TAG, "call " + method + " threw " + error);
        }
    }

    private void attach() throws Exception {
        Bundle info = getContentResolver().call(HARDWARE, "camera/info", "{}", null);
        JSONObject result = new JSONObject(info.getString("result"));
        JSONArray sizes = result.getJSONArray("consumerSizes");
        int width = 640, height = 480;
        boolean found = false;
        for (int i = 0; i < sizes.length(); i++) if ("640x480".equals(sizes.getString(i))) found = true;
        if (!found) {
            String[] parts = sizes.getString(sizes.length() - 1).split("x");
            width = Integer.parseInt(parts[0]);
            height = Integer.parseInt(parts[1]);
        }
        HandlerThread thread = new HandlerThread("probe-frames");
        thread.start();
        reader = ImageReader.newInstance(width, height, ImageFormat.PRIVATE, 4);
        reader.setOnImageAvailableListener(r -> {
            Image image = r.acquireLatestImage();
            if (image != null) { frames.incrementAndGet(); image.close(); }
        }, new Handler(thread.getLooper()));
        Bundle extras = new Bundle();
        extras.putParcelable("surface", reader.getSurface());
        extras.putBinder("token", TOKEN);
        extras.putParcelable("events", new Messenger(new Handler(Looper.getMainLooper(), message -> {
            Log.i(TAG, "event lost reason=" + message.getData().getString("reason"));
            return true;
        })));
        Bundle out = getContentResolver().call(HARDWARE, "camera/consumer/attach", "{}", extras);
        Log.i(TAG, "attach " + width + "x" + height + " -> " + out.getString("result"));
        Handler report = new Handler(thread.getLooper());
        report.post(new Runnable() {
            @Override public void run() {
                Log.i(TAG, "consumer frames=" + frames.get());
                report.postDelayed(this, 1000);
            }
        });
    }
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware.client;

import android.content.Context;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Messenger;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * How a system component (Live Talk's video encoder) receives camera frames from the hardware broker
 * instead of opening the camera itself. The caller keeps one instance per attached surface: its Binder
 * token is how the broker notices this process dying and drops the output, so agents keep their frames.
 *
 * The surface must have one of `camera/info` `consumerSizes`. The broker may drop the consumer on its
 * own (emergency stop, camera lost, the consumer stopped taking buffers); {@link Listener#lost} says why.
 */
public final class HardwareCameraClient {
    public static final Uri HARDWARE = Uri.parse("content://org.agentos.hardware.open-access");

    public interface Listener {
        /** `ESTOP`, `CONSUMER_STALLED`, `CONSUMER_DIED`, `DEVICE_LOCKED` or a camera loss code. Main thread. */
        void lost(String reason);
    }

    /** A refusal from the broker, with its contract error code. */
    public static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        public final String code;

        Refused(String code, String message) {
            super(code + ": " + message);
            this.code = code;
        }
    }

    private final Context context;
    private final Binder token = new Binder();
    private String consumerId;

    public HardwareCameraClient(Context context) {
        this.context = context.getApplicationContext();
    }

    /** `camera/info` `consumerSizes` as {width, height} pairs. Blocks on the provider call; not on the main thread. */
    public int[][] consumerSizes() throws Refused {
        JSONArray sizes = call("camera/info", "{}", null).optJSONArray("consumerSizes");
        int count = sizes == null ? 0 : sizes.length();
        int[][] out = new int[count][];
        for (int i = 0; i < count; i++) {
            String[] parts = sizes.optString(i).split("x");
            try {
                out[i] = new int[] {Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
            } catch (RuntimeException malformed) {
                throw new Refused("CAMERA_UNAVAILABLE", "malformed consumer size " + sizes.optString(i));
            }
        }
        return out;
    }

    /** Attaches [surface] as a camera output. Blocks on the provider call; do not call on the main thread. */
    public synchronized String attach(Surface surface, Listener listener) throws Refused {
        if (consumerId != null) throw new Refused("INVALID_ARGUMENT", "already attached as " + consumerId);
        Bundle extras = new Bundle();
        extras.putParcelable("surface", surface);
        extras.putBinder("token", token);
        extras.putParcelable("events", new Messenger(new Handler(Looper.getMainLooper(), message -> {
            synchronized (HardwareCameraClient.this) { consumerId = null; }
            listener.lost(message.getData().getString("reason", "CAMERA_UNAVAILABLE"));
            return true;
        })));
        JSONObject result = call("camera/consumer/attach", "{}", extras);
        consumerId = result.optString("consumerId");
        return consumerId;
    }

    /** Detaches if attached. Safe to call more than once. */
    public synchronized void detach() {
        if (consumerId == null) return;
        String id = consumerId;
        consumerId = null;
        try {
            call("camera/consumer/detach", new JSONObject().put("consumerId", id).toString(), null);
        } catch (Exception ignored) {
            // Already dropped by the broker; nothing left to release.
        }
    }

    private JSONObject call(String method, String arg, Bundle extras) throws Refused {
        try {
            Bundle out = context.getContentResolver().call(HARDWARE, method, arg, extras);
            JSONObject result = new JSONObject(out == null ? "{}" : out.getString("result", "{}"));
            if (!result.optBoolean("ok")) throw new Refused(result.optString("code", "CAMERA_UNAVAILABLE"), result.optString("message"));
            return result;
        } catch (Refused refused) {
            throw refused;
        } catch (Exception unavailable) {
            throw new Refused("CAMERA_UNAVAILABLE", String.valueOf(unavailable.getMessage()));
        }
    }
}

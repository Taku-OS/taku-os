// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** The island capsule's Stop button. Not exported: only this app's own PendingIntent reaches it. */
public final class EmergencyStopReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                HardwareBroker.get(context).emergencyStop("user pressed Stop");
            } catch (Exception error) {
                Log.e(HardwareBroker.TAG, "emergency stop", error);
            } finally {
                pending.finish();
            }
        }, "hardware-estop").start();
    }
}

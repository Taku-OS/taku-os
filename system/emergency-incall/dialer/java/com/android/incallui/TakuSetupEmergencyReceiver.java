// SPDX-License-Identifier: Apache-2.0
package com.android.incallui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.util.Log;

/**
 * TeleService's setup emergency dialer names the number it just called. The manifest requires
 * MODIFY_PHONE_STATE from the sender, and the shared sender identity must be the phone UID, so no
 * app can make an ordinary call look like a setup emergency call.
 */
public final class TakuSetupEmergencyReceiver extends BroadcastReceiver {
    static final String ACTION = "org.agentos.setupwizard.action.EMERGENCY_CALL_PLACED";
    static final String EXTRA_DIGITS = "org.agentos.setupwizard.extra.DIGITS";
    /** UserHandle.PER_USER_RANGE: the phone UID in any user is (user * 100000) + 1001. */
    private static final int PER_USER_RANGE = 100_000;

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (!ACTION.equals(intent.getAction())
                    || getSentFromUid() < 0
                    || getSentFromUid() % PER_USER_RANGE != Process.PHONE_UID
                    || !"com.android.phone".equals(getSentFromPackage())) {
                Log.w("TakuEmergencyInCall", "Ignored an unverified emergency call announcement");
                return;
            }
            TakuEmergencyInCall.announced(intent.getStringExtra(EXTRA_DIGITS));
        } catch (RuntimeException | Error failure) {
            Log.w("TakuEmergencyInCall", "Announcement ignored: " + failure.getClass().getSimpleName());
        }
    }
}

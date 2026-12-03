// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

/** Device-local gesture lease; reading it never starts recognition or a model. */
final class MeetingLookGlobalVoiceClient {
    private static final Uri URI = Uri.parse("content://org.agentos.assistant.global-voice");
    private final Context context;
    MeetingLookGlobalVoiceClient(Context context) { this.context = context.getApplicationContext(); }
    Bundle status(String id) { Bundle extras = new Bundle(); extras.putString("id", id); return call("status", extras); }
    void cancel(String id) { Bundle extras = new Bundle(); extras.putString("id", id); call("cancel", extras); }
    boolean continueGeneral(String text, String recommendationRequestId) {
        Bundle extras = new Bundle(); extras.putString("text", text);
        extras.putString("recommendationRequestId", recommendationRequestId);
        return call("continueGeneral", extras).getBoolean("ok", false);
    }
    private Bundle call(String method, Bundle extras) {
        try {
            Bundle result = context.getContentResolver().call(URI, method, null, extras);
            if (result != null) return result;
        } catch (RuntimeException unavailable) { }
        Bundle result = new Bundle(); result.putBoolean("ok", false); result.putString("code", "unavailable"); return result;
    }
}

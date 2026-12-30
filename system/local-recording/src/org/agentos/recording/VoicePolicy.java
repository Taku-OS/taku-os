// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import org.json.JSONObject;

/** The signed audio engine owns both the voice policy and the wake listener. */
final class VoicePolicy {
    private static final Uri SETTINGS = Uri.parse("content://org.agentos.audio.open-access");
    private final Context context;
    private boolean pausedHere;

    VoicePolicy(Context context) { this.context = context; }

    private JSONObject call(String request) throws Exception {
        PackageManager pm = context.getPackageManager();
        var provider = pm.resolveContentProvider(SETTINGS.getAuthority(), 0);
        if (provider == null || !"org.agentos.audio".equals(provider.packageName) ||
                pm.checkSignatures(context.getPackageName(), provider.packageName)
                        != PackageManager.SIGNATURE_MATCH) throw new SecurityException();
        Bundle answer = context.getContentResolver().call(SETTINGS, "settings", request, null);
        JSONObject envelope = new JSONObject(answer.getString("result"));
        if (!Boolean.TRUE.equals(envelope.get("ok"))) throw new IllegalStateException();
        return envelope.getJSONObject("result");
    }

    private JSONObject read() throws Exception { return call("{\"action\":\"read\"}"); }

    enum Access { ENABLED, DISABLED, UNKNOWN }

    Access access() {
        try {
            JSONObject value = read();
            Object ai = value.opt("enabled");
            Object audio = value.opt("audioEnabled");
            if (Boolean.FALSE.equals(ai) || Boolean.FALSE.equals(audio)) return Access.DISABLED;
            if (Boolean.TRUE.equals(ai) && Boolean.TRUE.equals(audio)) return Access.ENABLED;
        } catch (Exception unavailable) { /* do not extend the previous grant */ }
        return Access.UNKNOWN;
    }

    boolean yieldWake() throws Exception {
        JSONObject wake = read().getJSONObject("wake");
        if (!"listening".equals(wake.getString("state"))) return false;
        // A failed response can still mean the engine committed the pause.
        pausedHere = true;
        JSONObject reply = call("{\"action\":\"wakeControl\",\"mode\":\"pause\"}");
        if (!"paused".equals(reply.getJSONObject("wake").getString("state"))) throw new IllegalStateException();
        return true;
    }

    /** As soon as this recorder owns the mic, WakeYield keeps the listener suspended until
     * Android reports our release, including process death. Never change enabled or clear Stop. */
    void restore() throws Exception {
        if (!pausedHere) return;
        JSONObject wake = read().getJSONObject("wake");
        if (Boolean.TRUE.equals(wake.get("enabled")) && "paused".equals(wake.getString("state"))) {
            JSONObject reply = call("{\"action\":\"wakeControl\",\"mode\":\"resume\"}");
            if ("paused".equals(reply.getJSONObject("wake").getString("state"))) throw new IllegalStateException();
        }
        pausedHere = false;
    }
}

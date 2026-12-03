// SPDX-License-Identifier: Apache-2.0
package org.agentos.proactivity.api;

import org.json.JSONObject;

/** Adapts the recorded Pixel legacy hosts to the observer's current wire. */
public final class PixelLegacyProactivity {
    private static final String RESTORED_VERSION_NAME="0.5.1-legacy-island-restore";
    private static final String OBSERVER="org.agentos.shopping.tiktok", EVENT="org.agentos.shopping.garment_ready";
    private static final String SOURCE="org.agentos.shopping", TARGET="org.taku.tryon", CONSENT="live_frame_try_on_v2";
    private PixelLegacyProactivity() {}

    static boolean usesPlainView(long proactivityVersion, long surfacesVersion) {
        return proactivityVersion == 8 && surfacesVersion == 4;
    }

    private static boolean usesLegacyWire(long version, String versionName) {
        return version==8 || (version==10 && RESTORED_VERSION_NAME.equals(versionName));
    }

    static JSONObject spec(ObserverSpec spec, long proactivityVersion, String versionName, long surfacesVersion)throws Exception {
        JSONObject wire=ProactivityWire.spec(spec);
        if(!usesLegacyWire(proactivityVersion,versionName) || spec.prompt()==null)return wire;
        if(!OBSERVER.equals(spec.id()) || !EVENT.equals(spec.eventType())
                || !new PromptSpec("Try on","Not now").equals(spec.prompt()))
            throw new IllegalArgumentException("Unsupported legacy prompt");
        wire.remove("prompt");
        // Surfaces 4 only accepts wire v1/v2. Proactivity 8 sends its ordinary View hint
        // over v2; the observer still requires its existing explicit Try on confirmation.
        if (usesPlainView(proactivityVersion,surfacesVersion)) return wire;
        return wire.put("action",new JSONObject().put("id","try_on").put("label","Try on")
            .put("targetPackage",TARGET).put("consentCode",CONSENT)).put("hintPresentation","island");
    }

    /** Called only after the client verifies the reply's host UID and protocol version. */
    static JSONObject receipt(JSONObject message, long proactivityVersion, String versionName)throws Exception {
        if(!usesLegacyWire(proactivityVersion,versionName) || !"accepted".equals(message.opt("type"))
                || message.optJSONObject("result")==null)return message;
        JSONObject copy=new JSONObject(message.toString()),result=copy.getJSONObject("result");
        // This pinned legacy host cannot attest modern promptType; derive it only from its action receipt.
        result.remove("promptType");
        if(Boolean.TRUE.equals(copy.opt("ok")) && OBSERVER.equals(result.opt("observerId"))
                && SOURCE.equals(result.opt("sourcePackage")) && "try_on".equals(result.opt("actionId"))
                && "Try on".equals(result.opt("actionLabel")) && TARGET.equals(result.opt("targetPackage"))
                && CONSENT.equals(result.opt("consentCode"))) {
            // Preserve the genuine action/presentation lease fields for the phone-only card host.
            result.put("promptType","choice").put("actionId","accept");
        }
        return copy;
    }
}

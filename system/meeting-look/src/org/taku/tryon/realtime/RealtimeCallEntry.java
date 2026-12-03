// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;

/** Navigation-only entry modes. A caller cannot supply a package, meeting link, or model request. */
final class RealtimeCallEntry {
    static final String EXTRA_MODE = "org.taku.tryon.extra.CALL_MODE";
    static final String ZOOM_CHARACTER = "zoom_character";
    static boolean zoomCharacter(String mode) { return ZOOM_CHARACTER.equals(mode); }
    static String target(String mode) {
        return zoomCharacter(mode) ? "us.zoom.videomeetings" : "com.whatsapp";
    }
    static RealtimeEffectPreset preset(String mode) {
        return zoomCharacter(mode) ? RealtimeEffectPreset.CHARACTER : RealtimeEffectPreset.OUTFIT;
    }
    /** Dedicated Zoom snapshot; never reads or writes another scenario's selected model. */
    static MeetingLegacyRealtimeCallConfiguration zoomConfiguration(Context context) {
        return new MeetingLegacyRealtimeCallConfiguration(MeetingLegacyRealtimeCallConfiguration.Provider.LUCY,
                MeetingLegacyRealtimeCallConfiguration.GLOBAL);
    }
    static String zoomPrompt(String input) {
        // Keep the dedicated Zoom entry in the same outfit-only scope as Case 6.
        return RealtimeEffectPreset.COSPLAY.buildPrompt(input, true);

    }
    private RealtimeCallEntry() {}
}

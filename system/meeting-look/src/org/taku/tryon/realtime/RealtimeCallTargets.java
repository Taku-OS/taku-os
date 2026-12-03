// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Exact app navigation targets. Meeting links, IDs and arbitrary packages are not accepted. */
final class RealtimeCallTargets {
    static boolean allowed(String value) {
        return "com.google.android.apps.tachyon".equals(value) || "com.whatsapp".equals(value) || "us.zoom.videomeetings".equals(value);
    }
    static String label(String value) {
        if ("com.google.android.apps.tachyon".equals(value)) return "Google Meet";
        if ("com.whatsapp".equals(value)) return "WhatsApp";
        if ("us.zoom.videomeetings".equals(value)) return "Zoom";
        return "通话应用";
    }
}

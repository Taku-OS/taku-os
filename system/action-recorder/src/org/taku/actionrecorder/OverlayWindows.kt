package org.taku.actionrecorder

import android.view.WindowManager

/**
 * Marks a Taku overlay as a system application overlay (hidden API, platform-signed apps with
 * SYSTEM_APPLICATION_OVERLAY), so a non-touchable full-screen layer never blocks touches to the
 * app beneath it. Unavailable on other builds, where the window stays an ordinary overlay.
 */
internal fun markSystemOverlay(params: WindowManager.LayoutParams) {
    try {
        WindowManager.LayoutParams::class.java
            .getMethod("setSystemApplicationOverlay", Boolean::class.javaPrimitiveType)
            .invoke(params, true)
    } catch (_: Throwable) {
    }
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager

/**
 * Shared lock-screen and screen-off state across all Live Talk drivers (MOSS, Grok, Gemini).
 * Centralises device-lock checks so every driver applies the same lock-screen privacy and
 * video-masking rules instead of duplicating Keyguard/Power checks per provider.
 */
internal class LiveDevicePrivacy(
    context: Context,
    private val allowLockedRead: () -> Boolean = { true },
    private val allowAssistScreenshots: () -> Boolean = { true },
) {
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)

    /** True while the keyguard is locked or the display is off (non-interactive). */
    fun deviceLocked(): Boolean = keyguard.isKeyguardLocked || !power.isInteractive

    /** True when the device is locked/off and the user has disabled locked reads. */
    fun privateReadsBlocked(): Boolean = deviceLocked() && !allowLockedRead()

    /** True unless Android's `assist_screenshot_enabled` secure setting is explicitly turned off (0). */
    fun assistScreenshotsAllowed(): Boolean = allowAssistScreenshots()
}

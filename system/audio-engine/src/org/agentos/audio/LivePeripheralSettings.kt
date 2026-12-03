// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.provider.Settings

/**
 * Bring-up switch for the Live peripheral link, until pairing is stored with the Live settings:
 *
 *     settings put global taku_live_peripheral_url ws://<board>:8765/live
 *     settings put global taku_live_peripheral_token <token>     # optional; default [LivePeripheralConfig.DEMO_TOKEN]
 *     settings delete global taku_live_peripheral_url            # back to the phone's own microphone, speaker and camera
 *
 * Read when a Live Talk session opens. Global settings are readable by every app, so the token
 * stored here is a demo token for a trusted network, not a secret.
 */
internal object LivePeripheralSettings {
    const val URL = "taku_live_peripheral_url"
    const val TOKEN = "taku_live_peripheral_token"

    fun read(context: Context): LivePeripheralConfig? = LivePeripheralConfig.parse(
        Settings.Global.getString(context.contentResolver, URL), Settings.Global.getString(context.contentResolver, TOKEN))
}

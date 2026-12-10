// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.media.audiofx.AcousticEchoCanceler
import org.json.JSONObject

/**
 * The one AEC check shared by Live Talk, the Taku Audio status screen (`audio.capabilities`)
 * and the device probe (`content call ... --method capabilities`), so Agent and GUI agree.
 */
internal object AudioCapabilities {
    fun aecAvailable(): Boolean = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)

    /** Live Talk always opens; without AEC it runs turn-taking instead of full duplex. */
    fun liveTalkDuplex(aec: Boolean = aecAvailable()) = if(aec) LiveDuplex.FULL else LiveDuplex.TURN_TAKING

    fun json(): JSONObject {
        val aec = aecAvailable()
        return JSONObject().put("schema", "taku.audio-capabilities/1").put("aecAvailable", aec)
            .put("liveTalkDuplex", liveTalkDuplex(aec))
            .put("liveTalkDegradedReason", if(aec) JSONObject.NULL else LiveDuplex.AEC_UNAVAILABLE)
    }
}

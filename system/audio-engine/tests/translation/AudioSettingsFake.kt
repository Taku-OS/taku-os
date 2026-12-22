// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** The failure type and codes of AudioSettings.kt, without its Android and broker dependencies. */
internal class AudioSettingsFailure(val code: String, message: String) : Exception(message)

internal object AudioSettings {
    fun failure(code: String) = AudioSettingsFailure(code, code)
}

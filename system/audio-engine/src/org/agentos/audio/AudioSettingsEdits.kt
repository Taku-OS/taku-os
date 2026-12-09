// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context

/**
 * How the Taku Audio page turns one control the user touched into a settings command, so that a page
 * left open never writes back what it read earlier. Free of views; host tests run it against the
 * same broker fake as the open-access provider.
 *
 * Robot settings are patches: only the touched field travels and the configuration service keeps
 * the rest. The standby and wake commands carry all their fields on the wire, so [write] reads the
 * saved settings again and builds the command from that read plus the one changed field.
 */
internal object AudioSettingsEdits {
    /** A command built from the settings as they are saved right now, or null when there is nothing to change. */
    fun interface Edit { fun command(saved: AudioSettingsSnapshot): AudioSettingsCommand? }

    fun robotEnabled(enabled: Boolean) = AudioSettings.liveRobot(enabled = enabled)
    fun robotFps(fps: Int) = AudioSettings.liveRobot(fps = fps)
    /** Robot control cannot run without an address, so clearing it also turns robot control off. */
    fun robotEndpoint(address: String) = AudioSettings.liveRobot(enabled = if (address.isEmpty()) false else null, endpoint = address)

    fun standbyEnabled(enabled: Boolean) = Edit { AudioSettingsCommand.ConfigureLiveStandby(it.live.standby.copy(enabled = enabled)) }
    fun standbyLockWake(enabled: Boolean) = Edit { AudioSettingsCommand.ConfigureLiveStandby(it.live.standby.copy(lockScreenWakeEnabled = enabled)) }
    fun standbyTimeouts(hotSec: Int, coldSec: Int) = Edit {
        AudioSettingsCommand.ConfigureLiveStandby(it.live.standby.copy(hotTimeoutSec = hotSec, coldTimeoutSec = coldSec))
    }
    fun wakeEnabled(enabled: Boolean) = Edit { it.live.standby.let { saved -> AudioSettingsCommand.ConfigureWake(enabled, saved.wakeMode, saved.keywords) } }
    fun wakeMode(mode: String) = Edit { it.live.standby.let { saved -> AudioSettingsCommand.ConfigureWake(saved.alwaysOnWake, mode, saved.keywords) } }
    fun wakeKeywords(keywords: List<String>) = Edit { it.live.standby.let { saved -> AudioSettingsCommand.ConfigureWake(saved.alwaysOnWake, saved.wakeMode, keywords) } }
    /** After a reboot: listen again if wake is still wanted and [armed] says it is not running. */
    fun rearm(armed: () -> Boolean) = Edit {
        it.live.standby.takeIf { saved -> saved.alwaysOnWake && !armed() }?.let { saved -> AudioSettingsCommand.ConfigureWake(true, saved.wakeMode, saved.keywords) }
    }

    /**
     * Reads the saved settings, builds the command from them and sends it; returns the settings after
     * it (or as read, when [edit] has nothing to send). The read and the write are two requests: a
     * change landing between them can still be overwritten, which only a patch command rules out.
     */
    fun write(context: Context, edit: Edit): AudioSettingsSnapshot {
        val saved = AudioSettings.execute(context, AudioSettingsCommand.Read)
        val command = edit.command(saved) ?: return saved
        return AudioSettings.execute(context, command)
    }
}

/**
 * Decides when the open Taku Audio page reads the settings again: the configuration service pushes a
 * snapshot to its subscribers on every change, whoever made it. The first push after subscribing is
 * the current state (the page reads that itself when it comes to the front) and a repeated push
 * changes nothing; any other push means the page shows old values. Main thread only.
 */
internal class AudioSettingsFollow {
    private var last: String? = null
    private var pending = false

    /** A pushed snapshot arrived while the page is [busy] or not. True: read the settings now. */
    fun pushed(frame: String, busy: Boolean): Boolean {
        val first = last == null
        val changed = frame != last
        last = frame
        if (first || !changed) return false
        if (busy) { pending = true; return false }
        return true
    }

    /** The page finished a request. True: a change arrived meanwhile, read again. */
    fun idle(): Boolean = pending.also { pending = false }

    /** The page stopped listening; the next subscription starts over. */
    fun reset() { last = null; pending = false }
}

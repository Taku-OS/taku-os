// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.provider.Settings

/** Per-user Live Talk choices shared by the launcher, Audio settings and the engine. */
object LivePrivacy {
    const val ALLOW_LOCKED_READ = 1
    const val SHARE_SCREEN_BY_DEFAULT = 2
    private const val KEY = "taku_live_privacy"
    private const val ALL = ALLOW_LOCKED_READ or SHARE_SCREEN_BY_DEFAULT

    fun read(context: Context): Int? =
        Settings.Secure.getInt(context.contentResolver, KEY, -1).takeIf { it in 0..ALL }

    fun allows(context: Context, choice: Int): Boolean = ((read(context) ?: 0) and choice) != 0

    fun save(context: Context, choices: Int): Boolean {
        require(choices in 0..ALL)
        return Settings.Secure.putInt(context.contentResolver, KEY, choices)
    }
}

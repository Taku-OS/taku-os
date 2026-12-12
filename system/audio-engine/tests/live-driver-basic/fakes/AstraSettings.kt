// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context

internal object AstraSettings {
    var on = false
    fun enabled(context: Context) = on
    fun key(context: Context) = ""
}

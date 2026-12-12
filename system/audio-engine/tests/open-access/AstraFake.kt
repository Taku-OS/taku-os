// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.ParcelFileDescriptor
import org.json.JSONObject

internal object AstraSettings {
    fun update(context: Context, action: String?) = JSONObject().put("enabled", action == "enable")
    fun importPipe(context: Context) = ParcelFileDescriptor()
}

// SPDX-License-Identifier: Apache-2.0
package android.content

import java.io.File

class Context(val filesDir: File) {
    var activityStarts = 0
    fun startActivity(intent: Intent) { activityStarts++ }
}
class Intent(context: Context, target: Class<*>) {
    companion object { const val FLAG_ACTIVITY_NEW_TASK = 1; const val FLAG_ACTIVITY_CLEAR_TOP=2; const val FLAG_ACTIVITY_SINGLE_TOP=4 }
    fun addFlags(flags: Int) = this
}

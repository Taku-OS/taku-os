// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package android.provider
import android.content.ContentResolver
object Settings { object Global {
  val values = HashMap<String, String>()
  @JvmStatic fun getString(resolver: ContentResolver, name: String): String? = values[name]
} }

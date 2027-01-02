// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalkSetup touches.
package android.net
data class Uri(val value: String) { companion object { @JvmStatic fun parse(value: String) = Uri(value) } }

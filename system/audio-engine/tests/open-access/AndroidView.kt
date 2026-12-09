// SPDX-License-Identifier: Apache-2.0
// Host stand-in for the Surface a viewfinder caller passes to AudioOpenAccessProvider.
package android.view

class Surface {
    var released = false
    fun release() { released = true }
}

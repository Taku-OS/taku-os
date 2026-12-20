// SPDX-License-Identifier: Apache-2.0
package android.content.pm
class PackageManager {
    companion object { const val PERMISSION_GRANTED=0 }
    fun getPackagesForUid(uid: Int): Array<String>?=null
}

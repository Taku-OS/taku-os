// SPDX-License-Identifier: Apache-2.0
package android.net

class Uri private constructor(val value: String) {
    override fun toString() = value
    val encodedQuery get() = java.net.URI(value).rawQuery
    val encodedFragment get() = java.net.URI(value).rawFragment
    val encodedPath get() = java.net.URI(value).rawPath
    val path: String? get() = java.net.URI(value).path
    companion object { fun parse(value: String) = Uri(value) }
}

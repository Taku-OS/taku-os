// SPDX-License-Identifier: Apache-2.0
@file:Suppress("UNUSED_PARAMETER")
package android.content

import android.os.IBinder
import java.io.File
import java.util.concurrent.Executor

class ComponentName(pkg: String, cls: String)
class Intent { fun setComponent(name: ComponentName) = this }

class Context(val filesDir: File) {
    companion object {
        const val BIND_AUTO_CREATE = 1
        const val BIND_INCLUDE_CAPABILITIES = 2
    }
    val applicationContext = this
    val packageManager = Packages()
    val contentResolver: ContentResolver get() = error("Unexpected content resolver access")
    val mainExecutor = Executor { it.run() }
    fun checkSelfPermission(permission: String): Int = error("Unexpected recording")
    fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
        connection.onServiceConnected(null, object : IBinder {})
        return true
    }
    fun unbindService(connection: ServiceConnection) = Unit
}

class Packages {
    fun getPackageUid(pkg: String, flags: Int) = 0
    fun getPackageInfo(pkg: String, flags: Int) = this
    val signingInfo: Packages? get() = this
    val apkContentsSigners get() = arrayOf("test")
}

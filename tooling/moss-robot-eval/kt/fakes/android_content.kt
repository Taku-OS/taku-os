// SPDX-License-Identifier: Apache-2.0
package android.content
import java.util.concurrent.Executor
open class Context {
  private val services = java.util.concurrent.ConcurrentHashMap<Class<*>, Any>()
  fun <T> getSystemService(type: Class<T>): T = type.cast(services.getOrPut(type) { type.getDeclaredConstructor().newInstance() })
  fun checkSelfPermission(name: String): Int = if(name == "android.permission.CAPTURE_VIDEO_OUTPUT") -1 else 0
  val mainExecutor = Executor { it.run() }
}

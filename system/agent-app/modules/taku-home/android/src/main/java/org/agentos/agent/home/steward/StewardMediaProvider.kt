package org.agentos.agent.home.steward

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException
import java.util.concurrent.Executors

/** Fresco receives an app-private handle. Network authorization happens on the native worker. */
class StewardMediaProvider : ContentProvider() {
  private val workers = Executors.newFixedThreadPool(3) { Thread(it, "steward-media") }
  override fun onCreate() = true
  override fun getType(uri: Uri): String = "image/*"
  override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, sort: String?): Cursor? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
  override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int = 0

  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    val handle = uri.pathSegments.singleOrNull()?.takeIf { it.length == 36 } ?: throw FileNotFoundException()
    if (mode != "r") throw FileNotFoundException()
    val bridge = StewardBridge.get(requireNotNull(context))
    val (read, write) = ParcelFileDescriptor.createReliablePipe()
    workers.execute {
      val output = ParcelFileDescriptor.AutoCloseOutputStream(write)
      try { bridge.readMedia(handle, output) }
      catch (_: Exception) { runCatching { write.closeWithError("MEDIA_UNAVAILABLE") } }
      finally { runCatching { output.close() } }
    }
    return read
  }

  companion object { const val AUTHORITY = "org.agentos.agent.steward-media" }
}

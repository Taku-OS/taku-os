package org.agentos.agent.home.widgets

import android.content.ContentProviderClient
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import org.agentos.agent.home.feed.FeedException
import org.json.JSONObject

internal class MusicWidgetClient(private val context: Context, private val trustedCaller: Boolean) {
  fun requireTrusted() {
    if (!trustedCaller) throw FeedException("PERMISSION_DENIED", "Music widget control requires a trusted caller")
  }

  private fun signedProvider(): Boolean {
    val pm = context.packageManager
    val target = pm.resolveContentProvider(AUTHORITY, 0)?.packageName
    return target == PACKAGE && pm.checkSignatures(context.packageName, target) == PackageManager.SIGNATURE_MATCH
  }

  fun call(method: String, args: JSONObject): JSONObject {
    requireTrusted()
    if (!signedProvider())
      throw FeedException("PROVIDER_UNAVAILABLE", "Signed Taku Music is unavailable")
    val raw = context.contentResolver.call(URI, method, args.toString(), null)?.getString("result")
      ?: throw FeedException("PROVIDER_UNAVAILABLE", "Taku Music did not respond")
    val reply = JSONObject(raw)
    if (!reply.getBoolean("ok")) throw FeedException(reply.getString("code"), reply.getString("message"))
    return reply.getJSONObject("result")
  }

  fun observeWhileVisible(): ContentProviderClient? {
    var client: ContentProviderClient? = null
    try {
      if (!signedProvider()) return null
      client = context.contentResolver.acquireUnstableContentProviderClient(URI) ?: return null
      val reply = client.call("refresh", null, null)?.getString("result")
      if (reply != null && JSONObject(reply).optBoolean("ok")) return client
    } catch (error: Exception) {
      android.util.Log.w("TakuWidgets", "Music updates are unavailable", error)
    }
    client?.close()
    return null
  }

  companion object {
    private const val PACKAGE = "org.taku.musicwidgets"
    private const val AUTHORITY = "$PACKAGE.control"
    private val URI = Uri.parse("content://$AUTHORITY")
    fun isMusic(provider: String) = ComponentName.unflattenFromString(provider)?.packageName == PACKAGE
    fun supports(component: ComponentName) = component.packageName == PACKAGE &&
      (component.className == "$PACKAGE.Vinyl" || component.className == "$PACKAGE.Video")
  }
}

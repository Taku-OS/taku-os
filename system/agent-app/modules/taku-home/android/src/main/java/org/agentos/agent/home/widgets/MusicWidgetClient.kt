package org.agentos.agent.home.widgets

import android.os.IBinder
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

  /** Dispatch from a Binder or IO thread. Only the first layout step has a queue deadline. */
  fun execute(prepare: (HomeWidgetHost) -> WidgetOperation): JSONObject {
    check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
    val operation = org.agentos.agent.home.MainThread.mutate { prepare(HomeWidgetHost.get(context)) }
    if (operation is WidgetOperation.Complete) return operation.result
    operation as WidgetOperation.Music
    val id = operation.args.getInt("appWidgetId")
    try {
      val binding = call("configure", operation.args)
      if (!operation.place) return binding.put("status", "configured")
      return org.agentos.agent.home.MainThread.mutate(null) {
        HomeWidgetHost.get(context).finish(id).put("source", binding.getString("source"))
      }
    } catch (error: Exception) {
      if (operation.place) org.agentos.agent.home.MainThread.mutate(null) {
        val host = HomeWidgetHost.get(context)
        if (!host.isPlaced(id) && runCatching { host.request(id) }.isSuccess) host.cancel(id)
      }
      throw error
    }
  }

  fun observeWhileVisible(onDeath: Runnable): AutoCloseable? {
    if (!signedProvider()) return null
    val client = context.contentResolver.acquireUnstableContentProviderClient(URI) ?: return null
    try {
      val lifetime = client.call("observe", null, null)?.getBinder("lifetime")
      if (lifetime != null) {
        val recipient = IBinder.DeathRecipient { onDeath.run() }
        lifetime.linkToDeath(recipient, 0)
        return AutoCloseable {
          try { lifetime.unlinkToDeath(recipient, 0) } finally { client.close() }
        }
      }
    } catch (error: Exception) {
      android.util.Log.w("TakuWidgets", "Music updates are unavailable", error)
    }
    client.close()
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

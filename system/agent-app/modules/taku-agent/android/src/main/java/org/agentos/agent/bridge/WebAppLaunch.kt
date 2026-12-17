package org.agentos.agent.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle

/** A Chat receipt names an immutable version, never a URL, a file or an arbitrary Android component. */
internal object WebAppLaunch {
  private const val PACKAGE = "org.agentos.webpreview"
  private const val ACTIVITY = "$PACKAGE.PreviewActivity"
  private val projectPattern = Regex("[a-z][a-z0-9-]{0,47}")
  private val revisionPattern = Regex("[a-f0-9]{64}")

  internal data class Host(val packageName: String, val flags: Int)

  internal fun accepts(project: String, revision: String, resolve: () -> Host?, receipt: () -> Boolean): Boolean {
    if (!projectPattern.matches(project) || !revisionPattern.matches(revision)) return false
    return try {
      val host = resolve() ?: return false
      host.packageName == PACKAGE && host.flags and ApplicationInfo.FLAG_SYSTEM != 0 && receipt()
    } catch (_: Exception) { false }
  }

  // PackageManager and the provider can both block. Resolve again for every tap, off the UI thread.
  fun resolve(context: Context, project: String, revision: String): Intent? {
    val component = ComponentName(PACKAGE, ACTIVITY)
    val packages = context.packageManager
    val valid = accepts(project, revision, resolve = {
      val provider = packages.resolveContentProvider(PACKAGE, PackageManager.MATCH_SYSTEM_ONLY)
      val target = packages.getActivityInfo(component, PackageManager.MATCH_SYSTEM_ONLY)
      if (provider == null || !provider.exported || !target.exported || target.permission != "org.agentos.permission.AGENT_CLIENT"
        || target.packageName != PACKAGE || target.name != ACTIVITY) null
      else Host(provider.packageName, provider.applicationInfo.flags)
    }, receipt = {
      val params = Bundle().apply { putString("revision", revision) }
      context.contentResolver.call(Uri.parse("content://$PACKAGE"), "receipt", project, params)?.getBoolean("ok") == true
    })
    return if (valid) Intent().setComponent(component).putExtra("project", project).putExtra("revision", revision) else null
  }
}

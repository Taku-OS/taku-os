package org.agentos.agent.home.ui

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import com.facebook.react.interfaces.fabric.ReactSurface

/**
 * Home's React Native surfaces: My projects' page and Feed card, keyed by component name. A surface
 * keeps running while its view is detached, so the Feed scrolling the card away and back does not
 * run its JavaScript again. Feed card bodies and Panel pages are native and do not come through here.
 */
class ReactCardPool(private val activity: Activity) {
  val host: ReactHost? = (activity.application as? ReactApplication)?.reactHost
  private val surfaces = HashMap<String, ReactSurface>()
  private val attached = HashMap<String, Int>()

  /** The root's surface view, detached from any previous parent; null when React Native is unavailable. */
  fun acquireRoot(component: String, props: Bundle = Bundle()): View? {
    val reactHost = host ?: return null
    return try {
      val surface = surfaces.getOrPut(component) { reactHost.createSurface(activity, component, props).also { it.start() } }
      attached[component] = (attached[component] ?: 0) + 1
      surface.view?.also { (it.parent as? ViewGroup)?.removeView(it) }
    } catch (e: RuntimeException) {
      Log.e(TAG, "cannot start surface $component", e)
      null
    }
  }

  /** Detaches a root; [stop] also ends its surface (the page left the pager window). */
  fun releaseRoot(component: String, stop: Boolean) {
    val count = (attached[component] ?: 0) - 1
    if (count > 0) {
      attached[component] = count
      return
    }
    attached.remove(component)
    if (stop) surfaces.remove(component)?.stop()
  }

  fun destroy() {
    surfaces.values.forEach { runCatching { it.stop() } }
    surfaces.clear(); attached.clear()
  }

  private companion object {
    const val TAG = "TakuHomeCards"
  }
}

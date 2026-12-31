package org.agentos.agent.home.design

import android.graphics.Color
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import org.agentos.agent.home.R

/**
 * Draws behind transparent system bars, whose icons are light on a [dark] window and dark on any other, until this is
 * called again. Every window of Home says it here and nowhere else.
 */
fun ComponentActivity.drawBehindSystemBars(dark: Boolean) {
  val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
  enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
  val decor = window.decorView
  val icons = decor.getTag(R.id.taku_system_bar_icons) as? SystemBarIcons ?: SystemBarIcons(window).also {
    decor.setTag(R.id.taku_system_bar_icons, it)
    decor.viewTreeObserver.addOnPreDrawListener(it)
  }
  icons.dark = dark
}

/**
 * Keeps the icons as they were asked for. React Native has one host for all activities, and the `StatusBar` of a screen
 * colors the window of whichever is in front: that of the chat, which is dark by itself, turns them white on a light Home.
 * What another one changes asks for a frame, and is put right before that is drawn.
 */
private class SystemBarIcons(window: Window) : ViewTreeObserver.OnPreDrawListener {
  private val bars = WindowCompat.getInsetsController(window, window.decorView)
  var dark = false

  override fun onPreDraw(): Boolean {
    if (bars.isAppearanceLightStatusBars == dark) bars.isAppearanceLightStatusBars = !dark
    if (bars.isAppearanceLightNavigationBars == dark) bars.isAppearanceLightNavigationBars = !dark
    return true
  }
}

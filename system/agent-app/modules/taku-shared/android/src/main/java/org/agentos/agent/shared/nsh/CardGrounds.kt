package org.agentos.agent.shared.nsh

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Window
import org.agentos.genui.CardGround

/**
 * The color Chat's window has right now. The window changes it by itself when the system can no longer
 * blur what lies behind (battery saver), so a card reads it here instead of from the palette. [paint]
 * is the only way the window gets a color. Main thread only.
 */
object ChatWindowGround {
  var argb = Color.TRANSPARENT
    private set
  private val followers = LinkedHashSet<() -> Unit>()

  fun paint(window: Window, color: Int) {
    window.setBackgroundDrawable(ColorDrawable(color))
    if (color == argb) return
    argb = color
    followers.toList().forEach { it() }
  }

  /** Runs [onChange] after every change of [argb] until [unfollow]. */
  fun follow(onChange: () -> Unit) { followers += onChange }

  fun unfollow(onChange: () -> Unit) { followers -= onChange }
}

/**
 * What a card shown inside Chat's window stands on. Only a card of the chat itself takes Chat's
 * appearance; a Panel or Feed card there is a preview of Home and looks as it will on Home, which
 * follows the system: [systemDark]. A Panel has no ground of its own there, as on Home, where it
 * stands on the wallpaper: Chat draws its picture over Home's ground, and the window's color under
 * it would be Chat's appearance behind Home's ink.
 *
 * A card of the chat stands in a [frame] that Chat draws in its window, in the color of a reply. The
 * card's layer is below the window, whose hole takes both away, so its ground is the two together.
 */
fun NshSurface.groundInChat(chatDark: Boolean, systemDark: Boolean, frame: Int = Color.TRANSPARENT): CardGround = when (this) {
  NshSurface.CHAT -> CardGround(chatDark, frame over ChatWindowGround.argb)
  NshSurface.PANELS -> CardGround(systemDark, Color.TRANSPARENT)
  else -> CardGround(systemDark, ChatWindowGround.argb)
}

/** This color laid over [below], as a window composes two that both let something through. */
infix fun Int.over(below: Int): Int {
  val top = (this ushr 24) / 255f
  val rest = (below ushr 24) / 255f * (1 - top)
  val alpha = top + rest
  if (alpha <= 0f) return Color.TRANSPARENT
  fun channel(shift: Int) = (((this ushr shift and 0xFF) * top + (below ushr shift and 0xFF) * rest) / alpha + 0.5f).toInt().coerceIn(0, 255)
  return ((alpha * 255 + 0.5f).toInt().coerceIn(0, 255) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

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
 * follows the system: [systemDark].
 */
fun NshSurface.groundInChat(chatDark: Boolean, systemDark: Boolean): CardGround =
  CardGround(if (this == NshSurface.CHAT) chatDark else systemDark, ChatWindowGround.argb)

package org.agentos.genui

import android.graphics.Rect
import android.os.Bundle

/** Accessibility semantics in pixels relative to the mounted card, never screen coordinates. */
data class CardControl(
  val id: Int,
  val label: String,
  val role: String,
  val bounds: Rect,
  val clickable: Boolean,
  val enabled: Boolean,
  val selected: Boolean,
  val checkable: Boolean,
  val checked: Boolean,
) {
  fun encode() = Bundle().apply {
    putInt("id", id)
    putString("label", label)
    putString("role", role)
    putParcelable("bounds", bounds)
    putBoolean("click", clickable)
    putBoolean("enabled", enabled)
    putBoolean("selected", selected)
    putBoolean("checkable", checkable)
    putBoolean("checked", checked)
  }

  companion object {
    fun decode(data: Bundle) = with(data) {
      CardControl(getInt("id"), getString("label").orEmpty(), getString("role").orEmpty(),
        getParcelable("bounds", Rect::class.java) ?: Rect(), getBoolean("click"), getBoolean("enabled"),
        getBoolean("selected"), getBoolean("checkable"), getBoolean("checked"))
    }
  }
}
